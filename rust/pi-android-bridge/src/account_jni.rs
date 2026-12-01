//! Private JNI account transport. Slots hold only one operation and never persist a grant.
use super::account_upstream::{self, DeepSeek, Error, Message, Role};
use futures_util::StreamExt;
use jni::JNIEnv;
use jni::objects::{JObject, JString};
use jni::sys::{jboolean, jstring};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::mpsc;
use tokio::task::JoinHandle;

#[cfg(test)]
#[path = "account_jni_tests.rs"]
mod tests;

const MAX_INPUT: usize = 1024 * 1024;
const MAX_OPERATIONS: usize = 16;
static RUNTIME: OnceLock<Option<Runtime>> = OnceLock::new();
static SLOTS: OnceLock<Mutex<HashMap<String, Slot>>> = OnceLock::new();

#[derive(Deserialize)]
struct Args {
    version: String,
    locale: String,
    offset: i32,
    value: Value,
}

#[derive(Deserialize)]
struct ChatMessage {
    role: Role,
    text: String,
}

struct Slot {
    receiver: mpsc::Receiver<Value>,
    task: JoinHandle<()>,
}

impl Drop for Slot {
    fn drop(&mut self) {
        self.task.abort();
    }
}

fn slots() -> &'static Mutex<HashMap<String, Slot>> {
    SLOTS.get_or_init(|| Mutex::new(HashMap::new()))
}

pub(crate) fn runtime() -> Option<&'static Runtime> {
    RUNTIME
        .get_or_init(|| {
            Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .ok()
        })
        .as_ref()
}

fn required<'a>(value: &'a Value, key: &str) -> Result<&'a str, Error> {
    value
        .get(key)
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or(Error("invalid_request"))
}

async fn execute(
    client: &DeepSeek,
    op: &str,
    args: Args,
    tx: &mpsc::Sender<Value>,
) -> Result<Value, Error> {
    let offset = args.offset;
    let value = args.value;
    match op {
        "auth_init" => {
            let (id, url, ttl) = client
                .initialize(
                    required(&value, "state")?,
                    required(&value, "code_challenge")?,
                    required(&value, "redirect_uri")?,
                    offset,
                )
                .await?;
            Ok(
                json!({"authorize_id":id, "authorize_url":url, "expires_in_ms":ttl.as_millis() as u64}),
            )
        }
        "auth_exchange" => {
            let (grant, url) = client.exchange(value, offset).await?;
            Ok(json!({"token":grant,"authorized_url":url}))
        }
        "auth_cancel" => {
            client
                .cancel(
                    required(&value, "authorize_id")?,
                    required(&value, "code_verifier")?,
                    offset,
                )
                .await;
            Ok(json!({}))
        }
        "models" => Ok(json!({"models":client.models(required(&value,"token")?).await?})),
        "chat" => {
            let token = required(&value, "token")?;
            let model = required(&value, "model")?;
            let messages = serde_json::from_value::<Vec<ChatMessage>>(
                value
                    .get("messages")
                    .cloned()
                    .ok_or(Error("invalid_request"))?,
            )
            .map_err(|_| Error("invalid_request"))?;
            if messages.is_empty() || messages.len() > 25 {
                return Err(Error("invalid_request"));
            }
            let messages: Vec<_> = messages
                .into_iter()
                .map(|m| Message::new(m.role, m.text))
                .collect();
            let res = client.open_chat(token, model, &messages).await?;
            let stream = account_upstream::text_stream(res);
            futures_util::pin_mut!(stream);
            let mut has_text = false;
            while let Some(item) = stream.next().await {
                let text = item?;
                has_text |= !text.trim().is_empty();
                tx.send(json!({"type":"text", "text":text}))
                    .await
                    .map_err(|_| Error("cancelled"))?;
            }
            if !has_text {
                return Err(Error("empty_reply"));
            }
            Ok(json!({}))
        }
        _ => Err(Error("invalid_request")),
    }
}

fn start(id: String, op: String, serialized: String) -> bool {
    if id.len() != 36
        || !id.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-')
        || serialized.len() > MAX_INPUT
    {
        return false;
    }
    if !matches!(
        op.as_str(),
        "auth_init" | "auth_exchange" | "auth_cancel" | "models" | "chat"
    ) {
        return false;
    }
    let Ok(args) = serde_json::from_str::<Args>(&serialized) else {
        return false;
    };
    let Some(rt) = runtime() else {
        return false;
    };
    let Ok(mut slots) = slots().lock() else {
        return false;
    };
    if slots.len() >= MAX_OPERATIONS || slots.contains_key(&id) {
        return false;
    }
    let (tx, receiver) = mpsc::channel(8);
    let task = rt.spawn(async move {
        let result = match DeepSeek::new(args.version.clone(), &args.locale) {
            Ok(client) => execute(&client, &op, args, &tx).await,
            Err(err) => Err(err),
        };
        let event = match result {
            Ok(value) => json!({"type":"result","value":value}),
            Err(Error(code)) => json!({"type":"error","category":code}),
        };
        let _ = tx.send(event).await;
    });
    slots.insert(id, Slot { receiver, task });
    true
}

fn string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Option<String> {
    env.get_string(value).ok().map(Into::into)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_ai_assistance_operit_rescue_account_RescueRustAccountNative_start(
    mut env: JNIEnv<'_>,
    _obj: JObject<'_>,
    id: JString<'_>,
    op: JString<'_>,
    input: JString<'_>,
) -> jboolean {
    (match (
        string(&mut env, &id),
        string(&mut env, &op),
        string(&mut env, &input),
    ) {
        (Some(id), Some(op), Some(input)) => start(id, op, input),
        _ => false,
    }) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_ai_assistance_operit_rescue_account_RescueRustAccountNative_poll(
    mut env: JNIEnv<'_>,
    _obj: JObject<'_>,
    id: JString<'_>,
) -> jstring {
    let event = string(&mut env, &id)
        .and_then(|id| {
            let mut slots = slots().lock().ok()?;
            let slot = slots.get_mut(&id)?;
            Some(match slot.receiver.try_recv() {
                Ok(value) => value.to_string(),
                Err(mpsc::error::TryRecvError::Empty) => "".into(),
                Err(mpsc::error::TryRecvError::Disconnected) => {
                    r#"{"type":"error","category":"native_closed"}"#.into()
                }
            })
        })
        .unwrap_or_else(|| r#"{"type":"error","category":"native_closed"}"#.into());
    env.new_string(event)
        .map(JString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_ai_assistance_operit_rescue_account_RescueRustAccountNative_close(
    mut env: JNIEnv<'_>,
    _obj: JObject<'_>,
    id: JString<'_>,
) {
    if let Some(id) = string(&mut env, &id)
        && let Ok(mut slots) = slots().lock()
    {
        slots.remove(&id);
    }
}

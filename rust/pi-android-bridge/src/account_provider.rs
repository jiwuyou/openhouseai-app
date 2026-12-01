//! Pi Provider backed by Rescue's existing private account Messages transport.
#[path = "account_wire.rs"]
mod account_wire;

use crate::account_jni;
use crate::account_upstream::{DeepSeek, Error as AccountError};
use async_trait::async_trait;
use futures::{Stream, StreamExt};
use pi::{
    error::{Error, Result},
    provider::{Context, Provider, StreamEvent, StreamOptions},
    providers::anthropic::AnthropicProvider,
};
use std::{
    pin::Pin,
    sync::{Arc, Mutex},
};

pub const ID: &str = "deepseek-account";
pub type GrantSlot = Arc<Mutex<Option<String>>>;

type DiagnosticSink = Arc<dyn Fn(WireDiagnostic) + Send + Sync>;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct WireDiagnostic {
    pub leg: &'static str,
    pub phase: &'static str,
    pub category: &'static str,
    pub http_status: Option<u16>,
}

pub struct AccountProvider {
    client: DeepSeek,
    codec: AnthropicProvider,
    grant: GrantSlot,
    diagnostic: DiagnosticSink,
}

impl AccountProvider {
    pub fn new(model: &str, version: &str, locale: &str, grant: GrantSlot) -> Result<Self> {
        Ok(Self::with_client(
            model,
            DeepSeek::new(version.to_owned(), locale).map_err(account_error)?,
            grant,
        ))
    }

    pub(crate) fn with_client(model: &str, client: DeepSeek, grant: GrantSlot) -> Self {
        Self {
            client,
            codec: AnthropicProvider::new(model).with_provider_name(ID),
            grant,
            diagnostic: Arc::new(|_| {}),
        }
    }

    pub fn with_diagnostic(
        mut self,
        sink: impl Fn(WireDiagnostic) + Send + Sync + 'static,
    ) -> Self {
        self.diagnostic = Arc::new(sink);
        self
    }
}

fn account_error(error: AccountError) -> Error {
    let message = match error.0 {
        "session_expired" => {
            "rescue_account_session_expired: DeepSeek 账号会话已失效，请重新登录。"
        }
        "quota" => "DeepSeek 账号额度不足，未完成对话。",
        "rate_limit" => "DeepSeek 暂时限制了请求，请稍后再试。",
        _ => "DeepSeek 账号请求未完成。",
    };
    Error::provider(ID, message)
}

fn account_open_error(failure: crate::account_upstream::MessagesOpenError) -> Error {
    match failure.category.0 {
        "upstream_error" if failure.status.is_some() => Error::provider(
            ID,
            format!(
                "DeepSeek 账号服务拒绝了本次请求（HTTP {}）。",
                failure.status.unwrap_or_default()
            ),
        ),
        "headers_timeout" => Error::provider(ID, "等待 DeepSeek 账号服务响应超时。"),
        "connect_failed" => Error::provider(ID, "未能连接 DeepSeek 账号服务。"),
        "transport_failed" => Error::provider(ID, "DeepSeek 账号请求在收到响应前中断。"),
        _ => account_error(failure.category),
    }
}

struct AbortOnDrop(tokio::task::JoinHandle<()>);
impl Drop for AbortOnDrop {
    fn drop(&mut self) {
        self.0.abort();
    }
}

#[async_trait]
impl Provider for AccountProvider {
    fn name(&self) -> &str {
        ID
    }
    fn api(&self) -> &str {
        self.codec.api()
    }
    fn model_id(&self) -> &str {
        self.codec.model_id()
    }

    async fn stream(
        &self,
        context: &Context<'_>,
        options: &StreamOptions,
    ) -> Result<Pin<Box<dyn Stream<Item = Result<StreamEvent>> + Send>>> {
        // A trailing tool_result identifies the tool continuation in Pi's current request;
        // older tool results in history do not turn a new user request into a continuation.
        let leg = if matches!(
            context.messages.last(),
            Some(pi::model::Message::ToolResult(_))
        ) {
            "tool_continuation"
        } else {
            "request"
        };
        let sink = Arc::clone(&self.diagnostic);
        let emit = move |phase, category, http_status| {
            sink(WireDiagnostic {
                leg,
                phase,
                category,
                http_status,
            })
        };
        let grant = self
            .grant
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone()
            .ok_or_else(|| Error::provider(ID, "请先在维修助手中登录 DeepSeek 账号。"))?;
        // Keep known-good account wire settings, without copying any credential or API config into Pi's options.
        let account_options = StreamOptions {
            max_tokens: options.max_tokens,
            ..StreamOptions::default()
        };
        let mut body = serde_json::to_value(self.codec.build_request(context, &account_options))
            .map_err(|_| Error::provider(ID, "无法编码 DeepSeek 账号请求。"))?;
        body["thinking"] = serde_json::json!({"type":"disabled"});
        if account_wire::normalize_messages(&mut body["messages"]).is_err() {
            emit("before_stream", "invalid_request", None);
            return Err(Error::provider(
                ID,
                "本次工具历史存在缺失、重复或无法配对的记录，未发送账号请求。",
            ));
        }
        let runtime = account_jni::runtime()
            .ok_or_else(|| Error::provider(ID, "本机 Rust 账号引擎不可用。"))?;
        let client = self.client.clone();
        let (ready_tx, ready_rx) = futures::channel::oneshot::channel();
        let (tx, mut rx) = tokio::sync::mpsc::channel(8);
        let guard = AbortOnDrop(runtime.spawn(async move {
            let response = client.open_messages(&grant, &body).await;
            drop(grant);
            let response = match response {
                Ok(response) => {
                    if ready_tx.send(Ok(response.status().as_u16())).is_err() {
                        return;
                    }
                    response
                }
                Err(error) => {
                    let _ = ready_tx.send(Err(error));
                    return;
                }
            };
            let mut bytes = response.bytes_stream();
            while let Some(chunk) = bytes.next().await {
                let chunk = chunk
                    .map(|bytes| bytes.to_vec())
                    .map_err(|_| std::io::Error::other("DeepSeek stream interrupted"));
                if tx.send(chunk).await.is_err() {
                    break;
                }
            }
        }));
        let status = match ready_rx.await {
            Ok(Ok(status)) => status,
            Ok(Err(failure)) => {
                emit("before_stream", failure.category.0, failure.status);
                return Err(account_open_error(failure));
            }
            Err(_) => {
                emit("before_stream", "transport_ended", None);
                return Err(Error::provider(ID, "DeepSeek 账号请求已中断。"));
            }
        };
        let bytes = async_stream::stream! {
            let _guard = guard;
            while let Some(chunk) = rx.recv().await { yield chunk; }
        };
        let events = self.codec.decode_messages_stream(Box::pin(bytes), true);
        // Do not propagate arbitrary upstream error payloads into Pi's log or session metadata.
        Ok(Box::pin(events.map(move |event| match event {
            Err(_) | Ok(StreamEvent::Error { .. }) => {
                emit("stream", "stream_failed", Some(status));
                Err(Error::provider(ID, "DeepSeek 账号流式响应未完成。"))
            }
            other => other,
        })))
    }
}

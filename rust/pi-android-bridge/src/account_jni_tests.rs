use super::*;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::thread;
use std::time::{Duration, Instant};

const FIXTURE: &str = "example-fixture-grant";
const DELTA: &str = "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"模拟正文\"}}\n\n";

struct Request {
    route: String,
    headers: HashMap<String, String>,
    body: Value,
}

fn read_req(sock: &TcpStream) -> Request {
    sock.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let mut reader = BufReader::new(sock);
    let mut line = String::new();
    reader.read_line(&mut line).unwrap();
    let route = line.split_whitespace().nth(1).unwrap().to_owned();
    let mut headers = HashMap::new();
    loop {
        line.clear();
        assert!(reader.read_line(&mut line).unwrap() > 0);
        if line.trim().is_empty() {
            break;
        }
        let (k, v) = line.split_once(':').unwrap();
        headers.insert(k.to_ascii_lowercase(), v.trim().to_owned());
    }
    let size = headers
        .get("content-length")
        .map(|s| s.parse::<usize>().unwrap())
        .unwrap_or(0);
    assert!(size < 4000);
    let mut bytes = vec![0; size];
    reader.read_exact(&mut bytes).unwrap();
    Request {
        route,
        headers,
        body: if size == 0 {
            Value::Null
        } else {
            serde_json::from_slice(&bytes).unwrap()
        },
    }
}

fn fixture(
    handler: impl FnOnce(TcpListener) + Send + 'static,
) -> (DeepSeek, thread::JoinHandle<()>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let address = listener.local_addr().unwrap();
    listener.set_nonblocking(true).unwrap();
    (
        DeepSeek::for_test(format!("http://{address}")),
        thread::spawn(move || handler(listener)),
    )
}

fn accept(listener: &TcpListener) -> TcpStream {
    let until = Instant::now() + Duration::from_secs(7);
    loop {
        match listener.accept() {
            Ok((sock, _)) => {
                sock.set_nonblocking(false).unwrap();
                return sock;
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock && Instant::now() < until => {
                thread::sleep(Duration::from_millis(2))
            }
            Err(_) => panic!("mock request missing"),
        }
    }
}

fn respond(sock: &mut TcpStream, status: u16, mime: &str, body: &str) {
    write!(sock,"HTTP/1.1 {status} Fixture\r\nContent-Type: {mime}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",body.len()).unwrap();
}

fn envelope(data: Value) -> String {
    json!({"code":0,"data":{"biz_code":0,"biz_data":data}}).to_string()
}
fn args(value: Value) -> Args {
    Args {
        version: "0.0.1-fixture".into(),
        locale: "zh_CN".into(),
        offset: 28800,
        value,
    }
}
fn init() -> Args {
    args(
        json!({"state":"fixture-state","code_challenge":"fixture-challenge","redirect_uri":"http://127.0.0.1:12345/oauth/callback"}),
    )
}
fn chat() -> Args {
    args(
        json!({"token":FIXTURE,"model":"fixture-model","messages":[{"role":"user","text":"fixture prompt"}]}),
    )
}

#[tokio::test]
async fn loopback_init_cancel_exchange_models_and_stream_preserve_grant_boundary() {
    let (client, server) = fixture(|listener| {
        for (i, route) in [
            "/auth-api/v0/dsh/auth_init",
            "/auth-api/v0/dsh/auth_cancel",
            "/auth-api/v0/dsh/auth_init",
            "/auth-api/v0/dsh/auth_exchange",
            "/models",
            "/anthropic/v1/messages",
        ]
        .into_iter()
        .enumerate()
        {
            let mut sock = accept(&listener);
            let req = read_req(&sock);
            assert_eq!(req.route, route);
            let token = req.headers.get("x-dsh-auth-token").map(String::as_str);
            if i < 4 {
                assert!(token.is_none());
                assert!(
                    req.headers
                        .get("user-agent")
                        .is_some_and(|v| v.starts_with("OpenHouse-Rescue/"))
                );
                assert_eq!(req.headers["x-client-version"], "0.0.1-fixture");
            } else {
                assert_eq!(token, Some(FIXTURE));
            }
            let data = match i {
                0 | 2 => {
                    assert_eq!(req.body["code_challenge_method"], "S256");
                    assert_eq!(req.body["state"], "fixture-state");
                    json!({"authorize_id":"fixture-id","authorize_url":"https://platform.deepseek.com/dsh/authorize?a=fixture","expires_in":30})
                }
                1 => {
                    assert_eq!(req.body["authorize_id"], "fixture-id");
                    assert_eq!(req.body["code_verifier"], "fixture-verifier");
                    json!({})
                }
                3 => {
                    assert_eq!(req.body["code"], "fixture-code");
                    json!({"token":FIXTURE,"authorized_url":"https://platform.deepseek.com/dsh/authorized"})
                }
                4 => {
                    respond(
                        &mut sock,
                        200,
                        "application/json",
                        r#"{"data":[{"id":"fixture-model","input_modalities":["text"]},{"id":"non-text","input_modalities":["image"]}]}"#,
                    );
                    continue;
                }
                5 => {
                    assert_eq!(req.body["model"], "fixture-model");
                    assert_eq!(req.body["stream"], true);
                    assert_eq!(req.body["messages"][0]["content"][0]["type"], "text");
                    respond(
                        &mut sock,
                        200,
                        "text/event-stream",
                        &format!("{DELTA}data: {{\"type\":\"message_stop\"}}\n\n"),
                    );
                    continue;
                }
                _ => unreachable!(),
            };
            respond(&mut sock, 200, "application/json", &envelope(data));
        }
    });
    let (tx, mut rx) = mpsc::channel(8);
    let pending = execute(&client, "auth_init", init(), &tx).await.unwrap();
    assert_eq!(pending["expires_in_ms"], 30_000);
    assert!(pending.get("token").is_none());
    execute(
        &client,
        "auth_cancel",
        args(json!({"authorize_id":pending["authorize_id"],"code_verifier":"fixture-verifier"})),
        &tx,
    )
    .await
    .unwrap();
    let _ = execute(&client, "auth_init", init(), &tx).await.unwrap();
    let exchanged = execute(
        &client,
        "auth_exchange",
        args(json!({"code":"fixture-code"})),
        &tx,
    )
    .await
    .unwrap();
    assert_eq!(exchanged["token"], FIXTURE);
    let models = execute(
        &client,
        "models",
        args(json!({"token":exchanged["token"]})),
        &tx,
    )
    .await
    .unwrap();
    assert_eq!(models["models"].as_array().unwrap().len(), 1);
    assert_eq!(models["models"][0]["id"], "fixture-model");
    execute(&client, "chat", chat(), &tx).await.unwrap();
    assert_eq!(
        rx.try_recv().unwrap(),
        json!({"type":"text","text":"模拟正文"})
    );
    assert!(rx.try_recv().is_err());
    server.join().unwrap();
}

#[tokio::test]
async fn account_slot_cancel_disconnects_stalled_stream() {
    let (client, server) = fixture(|listener| {
        let mut sock = accept(&listener);
        assert_eq!(read_req(&sock).route, "/anthropic/v1/messages");
        write!(sock,"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n{:x}\r\n{}\r\n",DELTA.len(),DELTA).unwrap();
        sock.flush().unwrap();
        assert!(matches!(sock.read(&mut [0]), Ok(0)));
    });
    let (tx, receiver) = mpsc::channel(8);
    let task = tokio::spawn(async move {
        let _ = execute(&client, "chat", chat(), &tx).await;
    });
    let mut slot = Slot { receiver, task };
    let delta = tokio::time::timeout(Duration::from_secs(5), slot.receiver.recv())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(delta["text"], "模拟正文");
    drop(slot);
    // Joining on a blocking worker lets Tokio complete the connection shutdown.
    tokio::task::spawn_blocking(move || server.join().unwrap())
        .await
        .unwrap();
}

#[tokio::test]
async fn authorization_429_does_not_report_account_quota() {
    let (client, server) = fixture(|listener| {
        let mut sock = accept(&listener);
        assert_eq!(read_req(&sock).route, "/auth-api/v0/dsh/auth_init");
        respond(
            &mut sock,
            429,
            "application/json",
            r#"{"error":{"code":"insufficient_quota"}}"#,
        );
    });
    let (tx, _) = mpsc::channel(8);
    assert_eq!(
        execute(&client, "auth_init", init(), &tx).await,
        Err(Error("rate_limit"))
    );
    server.join().unwrap();
}

fn sse_frames(values: Vec<Value>) -> String {
    values
        .into_iter()
        .map(|value| format!("data: {value}\n\n"))
        .collect()
}

fn tool_reply(terminal: bool) -> String {
    let mut frames = vec![
        json!({"type":"message_start","message":{"id":"fixture","type":"message","role":"assistant","model":"account-model","usage":{"input_tokens":5,"output_tokens":0}}}),
        json!({"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"call-fixture","name":"read_file","input":{}}}),
        json!({"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"path\":"}}),
        json!({"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"\"fixture\"}"}}),
        json!({"type":"content_block_stop","index":0}),
        json!({"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":4}}),
    ];
    if terminal {
        frames.push(json!({"type":"message_stop"}));
    }
    sse_frames(frames)
}

fn text_reply(text: &str) -> String {
    sse_frames(vec![
        json!({"type":"message_start","message":{"id":"fixture","type":"message","role":"assistant","model":"fixture-model","usage":{"input_tokens":8,"output_tokens":0}}}),
        json!({"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}),
        json!({"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":text}}),
        json!({"type":"content_block_stop","index":0}),
        json!({"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":4}}),
        json!({"type":"message_stop"}),
    ])
}

#[test]
fn pi_session_api_account_api_keeps_history_summary_and_structured_tool_result() {
    use crate::account_provider::{AccountProvider, ID};
    use pi::providers::anthropic::AnthropicProvider;
    use std::sync::Arc;

    // Two HTTP transports on the same loopback fixture; actual API and account Messages codecs run.
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let origin = format!("http://{}", listener.local_addr().unwrap());
    listener.set_nonblocking(true).unwrap();
    let client = DeepSeek::for_test(origin.clone());
    let server = thread::spawn(move || {
        for stage in 0..4 {
            let mut sock = accept(&listener);
            let request = read_req(&sock);
            let body = request.body.to_string();
            assert_eq!(request.route, "/anthropic/v1/messages");
            let reply = if stage == 0 || stage == 3 {
                assert_eq!(
                    request.headers.get("x-api-key").map(String::as_str),
                    Some("test-key")
                );
                assert!(!request.headers.contains_key("x-dsh-auth-token"));
                assert_eq!(request.body["model"], "api-model");
                if stage == 3 {
                    for expected in [
                        "summary-fixture",
                        "api-before",
                        "account-final",
                        "read-result",
                        "call-fixture",
                    ] {
                        assert!(body.contains(expected), "missing {expected}: {body}");
                    }
                    text_reply("api-final")
                } else {
                    text_reply("api-before")
                }
            } else {
                assert_eq!(
                    request.headers.get("x-dsh-auth-token").map(String::as_str),
                    Some(FIXTURE)
                );
                assert!(!request.headers.contains_key("x-api-key"));
                assert_eq!(request.body["model"], "account-model");
                assert_eq!(request.body["system"], "You are helpful.");
                assert_eq!(request.body["tools"][0]["name"], "read_file");
                for expected in ["summary-fixture", "api-before", "account-question"] {
                    assert!(body.contains(expected), "missing {expected}: {body}");
                }
                if stage == 1 {
                    tool_reply(true)
                } else {
                    assert!(body.contains("\"type\":\"tool_use\""));
                    assert!(body.contains("\"tool_use_id\":\"call-fixture\""));
                    assert!(body.contains("read-result"));
                    text_reply("account-final")
                }
            };
            respond(&mut sock, 200, "text/event-stream", &reply);
        }
    });

    let directory = std::env::temp_dir().join(format!(
        "rescue-shared-pi-{}-{}",
        std::process::id(),
        crate::timestamp_ms()
    ));
    let path = directory.join("session.jsonl");
    let mut config = crate::tests::direct_provider_config();
    config.chat_id = directory.to_string_lossy().into();
    config.session_path = Some(path.to_string_lossy().into());
    config.provider = "fixture-api".into();
    config.api = "anthropic-messages".into();
    config.model = "api-model".into();
    config.base_url = format!("{origin}/anthropic/v1/messages");
    config.history = json!([{"role":"user","content":"legacy-user","timestamp":1},{"role":"assistant","content":"legacy-account","timestamp":2}]);
    let runtime = crate::RuntimeBuilder::current_thread()
        .with_reactor(crate::create_reactor().unwrap())
        .build()
        .unwrap();
    let api = || {
        Arc::new(
            AnthropicProvider::new("api-model")
                .with_provider_name("fixture-api")
                .with_base_url(&config.base_url),
        ) as Arc<dyn pi::provider::Provider>
    };
    let (mut first, opened) = runtime
        .block_on(crate::build_agent_session_with_provider(
            &config,
            runtime.handle(),
            Some(api()),
        ))
        .unwrap();
    assert_eq!(opened.message_count, 2);
    let first_result = runtime
        .block_on(first.prompt("api-question", |_| {}))
        .unwrap();
    assert!(
        crate::text_from_blocks(&first_result.content).contains("api-before"),
        "{first_result:?}"
    );
    drop(first);
    runtime.block_on(async {
        let mut session = pi::sdk::Session::open(path.to_str().unwrap())
            .await
            .unwrap();
        let first_kept = session.entries[2].base_id().unwrap().to_owned();
        session.append_compaction("summary-fixture".into(), first_kept, 1_000, None, None);
        session.save().await.unwrap();
    });

    let mut account_config = config.clone();
    account_config.provider = ID.into();
    account_config.model = "account-model".into();
    account_config.api_key.clear();
    account_config.image_input_supported = false;
    let grant = Arc::new(Mutex::new(Some(FIXTURE.into())));
    let (mut account, account_opened) = runtime
        .block_on(crate::build_agent_session_with_provider(
            &account_config,
            runtime.handle(),
            Some(Arc::new(AccountProvider::with_client(
                "account-model",
                client,
                grant,
            ))),
        ))
        .unwrap();
    assert_eq!(account_opened.session_id, opened.session_id);
    assert_eq!(account_opened.session_path, opened.session_path);
    let request_id = "fixture-tool-turn";
    crate::active_requests().lock().unwrap().insert(
        config.chat_id.clone(),
        crate::ActiveRequest::new(request_id.into()),
    );
    let tool_key =
        crate::bridge_android_tool_request_id(&config.chat_id, request_id, "call-fixture");
    let tool_host = thread::spawn(move || {
        let until = Instant::now() + Duration::from_secs(5);
        loop {
            if let Some(pending) = crate::pending_tools().lock().unwrap().remove(&tool_key) {
                pending
                    .sender
                    .send(
                        crate::parse_android_tool_completion(r#"{"content":"read-result"}"#)
                            .unwrap(),
                    )
                    .ok()
                    .unwrap();
                break;
            }
            assert!(Instant::now() < until, "Android tool request missing");
            thread::sleep(Duration::from_millis(2));
        }
    });
    let account_result = runtime
        .block_on(account.prompt("account-question", |event| {
            if let crate::AgentEvent::ToolExecutionStart {
                tool_call_id, args, ..
            } = event
            {
                assert_eq!(tool_call_id, "call-fixture");
                assert_eq!(args, json!({"path":"fixture"}));
            }
        }))
        .unwrap();
    assert!(
        crate::text_from_blocks(&account_result.content).contains("account-final"),
        "{account_result:?}"
    );
    tool_host.join().unwrap();
    crate::active_requests()
        .lock()
        .unwrap()
        .remove(&config.chat_id);
    drop(account);

    let (mut last, last_opened) = runtime
        .block_on(crate::build_agent_session_with_provider(
            &config,
            runtime.handle(),
            Some(api()),
        ))
        .unwrap();
    assert_eq!(last_opened.session_id, opened.session_id);
    let result = runtime
        .block_on(last.prompt("api-follow-up", |_| {}))
        .unwrap();
    assert!(
        crate::text_from_blocks(&result.content).contains("api-final"),
        "{result:?}"
    );
    server.join().unwrap();
    let persisted = std::fs::read_to_string(path).unwrap();
    assert_eq!(persisted.matches("legacy-account").count(), 1);
    assert!(!persisted.contains(FIXTURE));
}

#[test]
fn account_provider_rejects_expiry_and_truncated_tool_reply() {
    use crate::account_provider::AccountProvider;
    use pi::provider::{Context, Provider, StreamEvent, StreamOptions};
    use std::sync::Arc;
    let (client, server) = fixture(|listener| {
        let mut sock = accept(&listener);
        let _ = read_req(&sock);
        respond(&mut sock, 401, "text/plain", "private fixture body");
        let mut sock = accept(&listener);
        let _ = read_req(&sock);
        respond(&mut sock, 200, "text/event-stream", &tool_reply(false));
    });
    let provider = AccountProvider::with_client(
        "account-model",
        client,
        Arc::new(Mutex::new(Some(FIXTURE.into()))),
    );
    futures::executor::block_on(async {
        let ctxt = Context::default();
        let options = StreamOptions::default();
        let error = provider
            .stream(&ctxt, &options)
            .await
            .err()
            .unwrap()
            .to_string();
        assert!(error.contains("rescue_account_session_expired:"));
        assert!(!error.contains("private fixture body"));
        let events = provider
            .stream(&ctxt, &options)
            .await
            .unwrap()
            .collect::<Vec<_>>()
            .await;
        assert!(events.last().unwrap().is_err());
        assert!(
            !events
                .iter()
                .any(|item| matches!(item, Ok(StreamEvent::Done { .. })))
        );
    });
    server.join().unwrap();
}

fn runtime_status_reply() -> String {
    sse_frames(vec![
        json!({"type":"message_start","message":{"id":"fixture","type":"message","role":"assistant","model":"account-model","usage":{"input_tokens":5,"output_tokens":0}}}),
        json!({"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"status-call","name":"runtime_status","input":{}}}),
        json!({"type":"content_block_stop","index":0}),
        json!({"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":4}}),
        json!({"type":"message_stop"}),
    ])
}

#[test]
fn pi_accepts_runtime_status_error_as_a_structured_tool_result() {
    exercise_runtime_status_continuation(false);
}

#[test]
fn pi_diagnoses_http_rejection_after_runtime_status_without_fallback() {
    exercise_runtime_status_continuation(true);
}

fn exercise_runtime_status_continuation(reject: bool) {
    use crate::account_provider::{AccountProvider, ID, WireDiagnostic};
    use std::sync::Arc;

    const RESULT: &str =
        r#"{"target":"openhouse_wuxianpi_node","state":"unreachable","healthy":false}"#;
    let (client, server) = fixture(move |listener| {
        let mut sock = accept(&listener);
        let request = read_req(&sock);
        assert_eq!(request.body["tools"][0]["name"], "runtime_status");
        assert_eq!(request.headers["x-dsh-auth-token"], FIXTURE);
        assert!(!request.headers.contains_key("x-api-key"));
        respond(&mut sock, 200, "text/event-stream", &runtime_status_reply());

        let mut sock = accept(&listener);
        let request = read_req(&sock);
        assert_eq!(request.route, "/anthropic/v1/messages");
        assert_eq!(request.headers["x-dsh-auth-token"], FIXTURE);
        assert!(!request.headers.contains_key("x-api-key"));
        let messages = request.body["messages"].as_array().unwrap();
        assert_eq!(messages[0]["role"], "user");
        assert_eq!(messages[0]["content"][0]["text"], "fixture API history");
        let assistant = &messages[messages.len() - 2];
        let user = &messages[messages.len() - 1];
        assert_eq!(assistant["role"], "assistant");
        assert_eq!(
            assistant["content"][0],
            json!({"type":"tool_use","id":"status-call","name":"runtime_status","input":{}})
        );
        assert_eq!(user["role"], "user");
        assert_eq!(
            user["content"][0],
            json!({"type":"tool_result","tool_use_id":"status-call","content":[{"type":"text","text":RESULT}],"is_error":true})
        );
        if reject {
            respond(
                &mut sock,
                400,
                "application/json",
                r#"{"error":{"message":"fixture-private-response"}}"#,
            );
        } else {
            respond(
                &mut sock,
                200,
                "text/event-stream",
                &text_reply("fixture reply after unreachable runtime"),
            );
        }
        drop(sock);
        // Catch a request replay or silent fallback after the continuation failure.
        if reject {
            let until = Instant::now() + Duration::from_millis(300);
            while Instant::now() < until {
                match listener.accept() {
                    Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(5))
                    }
                    _ => panic!("unexpected request after failed continuation"),
                }
            }
        }
    });
    let mut config = crate::tests::direct_provider_config();
    config.chat_id = format!("fixture-runtime-status-{reject}");
    config.session_dir = Some(std::env::temp_dir().to_string_lossy().into_owned());
    config.provider = ID.into();
    config.api = "anthropic-messages".into();
    config.model = "account-model".into();
    config.api_key.clear();
    config.image_input_supported = false;
    config.tools[0].name = "runtime_status".into();
    config.tools[0].parameters = json!({"type":"object","additionalProperties":false});
    config.history = json!([
        {"role":"user","content":"fixture API history","timestamp":1},
        {"role":"assistant","content":"fixture API reply","timestamp":2},
    ]);
    let recorder = Arc::new(Mutex::new(Vec::new()));
    let recorded = Arc::clone(&recorder);
    let grant = Arc::new(Mutex::new(Some(FIXTURE.into())));
    let provider = AccountProvider::with_client("account-model", client, grant)
        .with_diagnostic(move |event| recorded.lock().unwrap().push(event));
    let runtime = crate::RuntimeBuilder::current_thread()
        .with_reactor(crate::create_reactor().unwrap())
        .build()
        .unwrap();
    let (mut handle, _) = runtime
        .block_on(crate::build_agent_session_with_provider(
            &config,
            runtime.handle(),
            Some(Arc::new(provider)),
        ))
        .unwrap();
    let request_id = "fixture-runtime-status-turn";
    crate::active_requests().lock().unwrap().insert(
        config.chat_id.clone(),
        crate::ActiveRequest::new(request_id.into()),
    );
    let key = crate::bridge_android_tool_request_id(&config.chat_id, request_id, "status-call");
    let host = thread::spawn(move || {
        let until = Instant::now() + Duration::from_secs(5);
        loop {
            if let Some(pending) = crate::pending_tools().lock().unwrap().remove(&key) {
                pending
                    .sender
                    .send(
                        crate::parse_android_tool_completion(
                            &json!({"content":RESULT,"isError":true}).to_string(),
                        )
                        .unwrap(),
                    )
                    .ok()
                    .unwrap();
                break;
            }
            assert!(Instant::now() < until, "no pending runtime_status call");
            thread::sleep(Duration::from_millis(2));
        }
    });
    let result = runtime.block_on(handle.prompt("Check business runtime", |_| {}));
    crate::active_requests()
        .lock()
        .unwrap()
        .remove(&config.chat_id);
    host.join().unwrap();
    server.join().unwrap();
    if reject {
        let error = match result {
            Ok(message) => message.error_message.unwrap_or_default(),
            Err(error) => error.to_string(),
        };
        assert!(error.contains("HTTP 400"), "{error}");
        assert!(!error.contains("fixture-private-response"));
        assert_eq!(
            *recorder.lock().unwrap(),
            [WireDiagnostic {
                leg: "tool_continuation",
                phase: "before_stream",
                category: "upstream_error",
                http_status: Some(400),
            }]
        );
    } else {
        assert!(
            crate::text_from_blocks(&result.unwrap().content)
                .contains("fixture reply after unreachable runtime")
        );
        assert!(recorder.lock().unwrap().is_empty());
    }
}

fn fixture_user(text: &str) -> pi::model::Message {
    pi::model::Message::User(pi::model::UserMessage {
        content: pi::model::UserContent::Text(text.into()),
        timestamp: 0,
    })
}

fn fixture_tool_calls(ids: &[&str]) -> pi::model::Message {
    use pi::model::{AssistantMessage, ContentBlock, Message, StopReason, ToolCall};
    Message::assistant(AssistantMessage {
        content: ids
            .iter()
            .map(|id| {
                ContentBlock::ToolCall(ToolCall {
                    id: (*id).into(),
                    name: "runtime_status".into(),
                    arguments: json!({}),
                    thought_signature: None,
                })
            })
            .collect(),
        stop_reason: StopReason::ToolUse,
        ..AssistantMessage::default()
    })
}

fn fixture_tool_result(id: &str, error: bool) -> pi::model::Message {
    use pi::model::{ContentBlock, Message, TextContent, ToolResultMessage};
    Message::tool_result(ToolResultMessage {
        tool_call_id: id.into(),
        tool_name: "runtime_status".into(),
        content: vec![ContentBlock::Text(TextContent::new(format!(
            "fixture {id}"
        )))],
        details: None,
        is_error: error,
        timestamp: 0,
    })
}

fn wire_call(id: &str) -> Value {
    json!({"type":"tool_use","id":id,"name":"runtime_status","input":{}})
}

fn wire_result(id: &str, error: bool) -> Value {
    let mut value = json!({"type":"tool_result","tool_use_id":id,"content":[wire_text(&format!("fixture {id}"))]});
    if error {
        value["is_error"] = json!(true);
    }
    value
}

fn wire_text(text: &str) -> Value {
    json!({"type":"text","text":text})
}

fn assert_strict_account_wire(history: Vec<pi::model::Message>, expected: Value) {
    use crate::account_provider::AccountProvider;
    use pi::provider::{Context, Provider, StreamEvent, StreamOptions};
    use std::sync::Arc;
    let (client, server) = fixture(move |listener| {
        let mut socket = accept(&listener);
        let request = read_req(&socket);
        assert_eq!(request.headers["x-dsh-auth-token"], FIXTURE);
        assert!(!request.headers.contains_key("x-api-key"));
        if request.body["messages"] == expected {
            respond(
                &mut socket,
                200,
                "text/event-stream",
                &text_reply("fixture accepted normalized history"),
            );
        } else {
            respond(
                &mut socket,
                400,
                "application/json",
                r#"{"error":{"message":"strict fixture: tool group/order mismatch"}}"#,
            );
        }
    });
    let context = Context::owned(None, history, Vec::new());
    let provider = AccountProvider::with_client(
        "account-model",
        client,
        Arc::new(Mutex::new(Some(FIXTURE.into()))),
    );
    let result = futures::executor::block_on(async {
        let events = provider.stream(&context, &StreamOptions::default()).await?;
        events
            .collect::<Vec<_>>()
            .await
            .into_iter()
            .collect::<Result<Vec<_>, _>>()
    });
    server.join().unwrap();
    let events = result.expect("strict fixture must accept captured account wire request");
    assert!(
        events
            .iter()
            .any(|event| matches!(event, StreamEvent::Done { .. }))
    );
}

#[test]
fn account_wire_groups_two_tool_results_in_the_immediate_user_turn() {
    let history = vec![
        fixture_user("check"),
        fixture_tool_calls(&["a", "b"]),
        fixture_tool_result("b", true),
        fixture_tool_result("a", false),
    ];
    assert_strict_account_wire(
        history,
        json!([
            {"role":"user","content":[wire_text("check")]},
            {"role":"assistant","content":[wire_call("a"),wire_call("b")]},
            {"role":"user","content":[wire_result("b",true),wire_result("a",false)]},
        ]),
    );
}

#[test]
fn account_wire_replays_two_tool_rounds_then_a_normal_request_without_crossing_assistant_turns() {
    let history = vec![
        fixture_user("check"),
        fixture_tool_calls(&["a", "b"]),
        fixture_tool_result("a", false),
        fixture_tool_result("b", true),
        fixture_tool_calls(&["c", "d"]),
        fixture_tool_result("c", true),
        fixture_user("ordinary follow-up"),
        fixture_tool_result("d", false),
        fixture_user("more text"),
        pi::model::Message::assistant(pi::model::AssistantMessage {
            content: vec![pi::model::ContentBlock::Text(pi::model::TextContent::new(
                "previous complete reply",
            ))],
            ..pi::model::AssistantMessage::default()
        }),
        fixture_user("new turn after tool history"),
    ];
    assert_strict_account_wire(
        history,
        json!([
            {"role":"user","content":[wire_text("check")]},
            {"role":"assistant","content":[wire_call("a"),wire_call("b")]},
            {"role":"user","content":[wire_result("a",false),wire_result("b",true)]},
            {"role":"assistant","content":[wire_call("c"),wire_call("d")]},
            {"role":"user","content":[wire_result("c",true),wire_result("d",false),wire_text("ordinary follow-up"),wire_text("more text")]},
            {"role":"assistant","content":[wire_text("previous complete reply")]},
            {"role":"user","content":[wire_text("new turn after tool history")]},
        ]),
    );
}

#[test]
fn account_wire_keeps_a_plain_user_request_compatible() {
    assert_strict_account_wire(
        vec![fixture_user("plain question")],
        json!([
            {"role":"user","content":[wire_text("plain question")]},
        ]),
    );
}

#[test]
fn account_wire_blocks_cancelled_partial_history_locally_without_synthesizing_results() {
    use crate::account_provider::{AccountProvider, WireDiagnostic};
    use pi::provider::{Context, Provider, StreamOptions};
    use std::sync::Arc;
    let (client, server) = fixture(|listener| {
        let until = Instant::now() + Duration::from_millis(300);
        while Instant::now() < until {
            match listener.accept() {
                Ok((mut socket, _)) => {
                    respond(
                        &mut socket,
                        418,
                        "text/plain",
                        "invalid fixture unexpectedly sent",
                    );
                    panic!("incomplete history must not send an HTTP request");
                }
                Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(5))
                }
                Err(error) => panic!("fixture failed: {error}"),
            }
        }
    });
    let history = vec![
        fixture_user("first request"),
        fixture_tool_calls(&["finished", "cancelled"]),
        fixture_tool_result("finished", false),
        fixture_user("request after cancellation"),
    ];
    let original = serde_json::to_value(&history).unwrap();
    let context = Context::owned(None, history, Vec::new());
    let recorded = Arc::new(Mutex::new(Vec::new()));
    let sink = Arc::clone(&recorded);
    let provider = AccountProvider::with_client(
        "account-model",
        client,
        Arc::new(Mutex::new(Some(FIXTURE.into()))),
    )
    .with_diagnostic(move |event| sink.lock().unwrap().push(event));
    let error = futures::executor::block_on(provider.stream(&context, &StreamOptions::default()))
        .err()
        .expect("expected local validation error")
        .to_string();
    assert!(error.contains("未发送账号请求"));
    assert_eq!(
        serde_json::to_value(context.messages.as_ref()).unwrap(),
        original
    );
    assert_eq!(
        *recorded.lock().unwrap(),
        [WireDiagnostic {
            leg: "request",
            phase: "before_stream",
            category: "invalid_request",
            http_status: None,
        }]
    );
    server.join().unwrap();
}

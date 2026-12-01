//! Port of deepseek-rust-chat/src/upstream.rs with the project owner's permission.
//! Source SHA-256: 79a7229175300758a113554a1670fed587aa0f914d1968788178ba2c5d12f9a0.
//! Fixed DeepSeek endpoints, Platform grant exchange, and Messages SSE decoding.

use futures_util::{Stream, StreamExt};
use reqwest::{Client, RequestBuilder, Response, StatusCode, header::HeaderValue};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{collections::HashSet, time::Duration};
use url::Url;

const PLATFORM: &str = "https://platform.deepseek.com";
const INFERENCE: &str = "https://api.deepseek.com";
const TOKEN_HEADER: &str = "x-dsh-auth-token";
const MAX_JSON: usize = 256 * 1024;
const MAX_EVENT: usize = 128 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Error(pub &'static str);

/// No URL, payload or error Debug string crosses the account Messages boundary.
#[derive(Debug, Clone, Copy)]
pub struct MessagesOpenError {
    pub category: Error,
    pub status: Option<u16>,
}

impl From<Error> for MessagesOpenError {
    fn from(category: Error) -> Self {
        Self {
            category,
            status: None,
        }
    }
}

#[derive(Clone)]
pub struct DeepSeek {
    client: Client,
    platform_origin: String,
    inference_origin: String,
    version: String,
    locale: &'static str,
}

#[derive(Deserialize)]
struct Envelope<T> {
    code: i64,
    data: Option<Business<T>>,
}

#[derive(Deserialize)]
struct Business<T> {
    biz_code: i64,
    biz_data: Option<T>,
}

#[derive(Deserialize)]
struct Init {
    authorize_id: String,
    authorize_url: String,
    expires_in: f64,
}

#[derive(Deserialize)]
struct Exchange {
    token: String,
    authorized_url: String,
}

#[derive(Clone, Serialize)]
pub struct Message {
    role: Role,
    content: [Text; 1],
}

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Role {
    User,
    Assistant,
}

#[derive(Clone, Serialize)]
struct Text {
    #[serde(rename = "type")]
    kind: &'static str,
    text: String,
}

impl Message {
    pub fn new(role: Role, text: String) -> Self {
        Self {
            role,
            content: [Text { kind: "text", text }],
        }
    }
}

#[derive(Clone, Serialize)]
pub struct Model {
    pub id: String,
    pub name: String,
}

impl DeepSeek {
    fn client_builder(version: &str) -> reqwest::ClientBuilder {
        Client::builder()
            .user_agent(format!("OpenHouse-Rescue/{version}"))
            .retry(reqwest::retry::never())
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(10))
            .read_timeout(Duration::from_secs(60))
    }

    pub fn new(version: String, locale: &str) -> Result<Self, Error> {
        if version.is_empty()
            || version.len() > 100
            || !version
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b".+_-".contains(&b))
        {
            return Err(Error("bad_client_version"));
        }
        let client = Self::client_builder(&version)
            .build()
            .map_err(|_| Error("network_error"))?;
        Ok(Self {
            client,
            platform_origin: PLATFORM.into(),
            inference_origin: INFERENCE.into(),
            version,
            locale: if locale == "zh_CN" { "zh_CN" } else { "en_US" },
        })
    }

    #[cfg(test)]
    pub fn for_test(origin: String) -> Self {
        // Only tests can aim at a local mock HTTP service.
        Self {
            client: Self::client_builder("0.0.1-fixture")
                .no_proxy()
                .build()
                .unwrap(),
            version: "0.0.1-fixture".into(),
            locale: "zh_CN",
            platform_origin: origin.clone(),
            inference_origin: origin,
        }
    }

    async fn platform<T: DeserializeOwned>(
        &self,
        endpoint: &str,
        body: Value,
        offset: i32,
        seconds: u64,
    ) -> Result<Option<T>, Error> {
        let req = self
            .client
            .post(format!("{}/auth-api/v0/{endpoint}", self.platform_origin))
            .timeout(Duration::from_secs(seconds))
            .header("x-client-platform", "web")
            .header("x-client-version", &self.version)
            .header("x-client-bundle-id", "")
            .header("x-client-locale", self.locale)
            .header("x-client-timezone-offset", offset.to_string())
            .json(&body);
        let response: Value = read_json(checked(req, false).await?).await?;
        let envelope: Envelope<T> =
            serde_json::from_value(response).map_err(|_| Error("invalid_response"))?;
        match (envelope.code, envelope.data) {
            (0, Some(data)) if data.biz_code == 0 => Ok(data.biz_data),
            _ => Err(Error("upstream_error")),
        }
    }

    pub async fn initialize(
        &self,
        state: &str,
        challenge: &str,
        redirect: &str,
        offset: i32,
    ) -> Result<(String, String, Duration), Error> {
        let init: Init = self
            .platform(
                "dsh/auth_init",
                json!({
                    "state": state, "code_challenge": challenge, "code_challenge_method": "S256",
                    "redirect_uri": redirect, "locale": self.locale, "login_source": "web"
                }),
                offset,
                15,
            )
            .await?
            .ok_or(Error("invalid_response"))?;
        if init.authorize_id.is_empty() || !init.expires_in.is_finite() || init.expires_in <= 0.0 {
            return Err(Error("invalid_response"));
        }
        let authorize = browser_url(&init.authorize_url, "/dsh/authorize")?;
        Ok((
            init.authorize_id,
            authorize.into(),
            Duration::from_secs_f64(init.expires_in.min(600.0)),
        ))
    }

    pub async fn exchange(&self, body: Value, offset: i32) -> Result<(String, String), Error> {
        let grant: Exchange = self
            .platform("dsh/auth_exchange", body, offset, 15)
            .await?
            .ok_or(Error("invalid_response"))?;
        if grant.token.is_empty()
            || grant.token.len() > 8192
            || grant.token.starts_with("dsh_mock_")
            || !grant.token.bytes().all(|b| b.is_ascii_graphic())
        {
            return Err(Error("invalid_response"));
        }
        let mut done = browser_url(&grant.authorized_url, "/dsh/authorized")?;
        let query: Vec<_> = done
            .query_pairs()
            .filter(|(key, _)| key != "login_source")
            .map(|(k, v)| (k.into_owned(), v.into_owned()))
            .collect();
        done.query_pairs_mut()
            .clear()
            .extend_pairs(query)
            .append_pair("login_source", "web");
        Ok((grant.token, done.into()))
    }

    pub async fn cancel(&self, id: &str, verifier: &str, offset: i32) {
        let _ = self
            .platform::<Value>(
                "dsh/auth_cancel",
                json!({
                    "authorize_id": id, "code_verifier": verifier
                }),
                offset,
                4,
            )
            .await;
    }

    pub async fn models(&self, token: &str) -> Result<Vec<Model>, Error> {
        let req = self
            .client
            .get(format!("{}/models", self.inference_origin))
            .timeout(Duration::from_secs(20))
            .header(TOKEN_HEADER, sensitive_grant(token)?)
            .header("accept", "application/json");
        let value: Value = read_json(checked(req, true).await?).await?;
        let rows = value
            .get("data")
            .and_then(Value::as_array)
            .ok_or(Error("invalid_response"))?;
        let mut seen = HashSet::new();
        let mut models = Vec::new();
        for row in rows {
            if let Some(id) = row.get("id").and_then(Value::as_str) {
                if id.is_empty()
                    || id.len() > 100
                    || !id
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"._:-".contains(&b))
                {
                    continue;
                }
                if row
                    .get("input_modalities")
                    .and_then(Value::as_array)
                    .is_some_and(|m| !m.iter().any(|v| v.as_str() == Some("text")))
                    || !seen.insert(id)
                {
                    continue;
                }
                let name = row
                    .get("name")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .unwrap_or(id);
                models.push(Model {
                    id: id.to_owned(),
                    name: name.chars().take(100).collect(),
                });
                if models.len() == 50 {
                    break;
                }
            }
        }
        if models.is_empty() {
            return Err(Error("no_models"));
        }
        Ok(models)
    }

    pub async fn open_chat(
        &self,
        token: &str,
        model: &str,
        messages: &[Message],
    ) -> Result<Response, Error> {
        self.open_messages(
            token,
            &json!({ "model": model, "max_tokens": 4096, "stream": true,
            "thinking": { "type": "disabled" }, "messages": messages }),
        )
        .await
        .map_err(|e| match e.category.0 {
            "headers_timeout" | "connect_failed" | "transport_failed" => Error("network_error"),
            _ => e.category,
        })
    }

    pub async fn open_messages(
        &self,
        token: &str,
        body: &Value,
    ) -> Result<Response, MessagesOpenError> {
        let req = self
            .client
            .post(format!("{}/anthropic/v1/messages", self.inference_origin))
            .timeout(Duration::from_secs(300))
            .header(TOKEN_HEADER, sensitive_grant(token)?)
            .header("anthropic-version", "2023-06-01")
            .header("accept", "text/event-stream")
            .json(body);
        // Separate time to response headers from the full streaming deadline.
        let response = tokio::time::timeout(Duration::from_secs(60), req.send())
            .await
            .map_err(|_| Error("headers_timeout"))?
            .map_err(|error| {
                Error(if error.is_timeout() {
                    "headers_timeout"
                } else if error.is_connect() {
                    "connect_failed"
                } else {
                    "transport_failed"
                })
            })?;
        let status = response.status().as_u16();
        if response.status().is_success() {
            return Ok(response);
        }
        // Classification of the few recognized quota codes is best-effort. Do not
        // lose a confirmed HTTP status or wait on a stalled rejection body.
        let result = tokio::time::timeout(Duration::from_secs(3), checked_response(response, true))
            .await
            .unwrap_or_else(|_| {
                Err(Error(if status == 429 {
                    "rate_limit"
                } else {
                    "upstream_error"
                }))
            });
        result.map_err(|category| MessagesOpenError {
            category,
            status: Some(status),
        })
    }
}

fn sensitive_grant(token: &str) -> Result<HeaderValue, Error> {
    let mut value = HeaderValue::from_str(token).map_err(|_| Error("invalid_request"))?;
    value.set_sensitive(true);
    Ok(value)
}

async fn checked(req: RequestBuilder, authenticated: bool) -> Result<Response, Error> {
    let res = req.send().await.map_err(|_| Error("network_error"))?;
    checked_response(res, authenticated).await
}

async fn checked_response(res: Response, authenticated: bool) -> Result<Response, Error> {
    let status = res.status();
    if status.is_success() {
        return Ok(res);
    }
    if authenticated && status == StatusCode::UNAUTHORIZED {
        return Err(Error("session_expired"));
    }
    if authenticated
        && matches!(status.as_u16(), 400 | 402 | 429)
        && read_json::<Value>(res)
            .await
            .is_ok_and(|value| quota(&value))
    {
        return Err(Error("quota"));
    }
    Err(Error(if status == StatusCode::TOO_MANY_REQUESTS {
        "rate_limit"
    } else {
        "upstream_error"
    }))
}

async fn read_json<T: DeserializeOwned>(mut res: Response) -> Result<T, Error> {
    let mut buf = Vec::new();
    while let Some(chunk) = res.chunk().await.map_err(|_| Error("network_error"))? {
        if chunk.len() > MAX_JSON - buf.len() {
            return Err(Error("invalid_response"));
        }
        buf.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&buf).map_err(|_| Error("invalid_response"))
}

fn quota(value: &Value) -> bool {
    matches!(
        value.pointer("/error/code").and_then(Value::as_str),
        Some("insufficient_balance" | "insufficient_quota" | "insufficient_credits")
    )
}

fn browser_url(raw: &str, path: &str) -> Result<Url, Error> {
    if !(raw.starts_with("https://platform.deepseek.com/")
        || raw.starts_with("https://platform.deepseek.com:443/"))
        || !raw
            .bytes()
            .all(|b| b.is_ascii_graphic() && b != b'\\' && b != b'#')
    {
        return Err(Error("invalid_response"));
    }
    let url = Url::parse(raw).map_err(|_| Error("invalid_response"))?;
    if url.path() != path {
        return Err(Error("invalid_response"));
    }
    Ok(url)
}

#[derive(Default)]
struct Sse {
    partial: Vec<u8>,
    data: Vec<u8>,
}

impl Sse {
    fn push(&mut self, bytes: &[u8]) -> Result<Option<Value>, Error> {
        if bytes.len() > MAX_EVENT - self.partial.len() {
            return Err(Error("invalid_response"));
        }
        self.partial.extend_from_slice(bytes);
        if !bytes.ends_with(b"\n") {
            return Ok(None);
        }
        let line = &self.partial[..self.partial.len() - 1];
        let line = line.strip_suffix(b"\r").unwrap_or(line);
        let event = if line.is_empty() && !self.data.is_empty() {
            let value =
                serde_json::from_slice(&self.data).map_err(|_| Error("invalid_response"))?;
            self.data.clear();
            Some(value)
        } else {
            if let Some(part) = line.strip_prefix(b"data:") {
                let part = part.strip_prefix(b" ").unwrap_or(part);
                if part.len() >= MAX_EVENT - self.data.len() {
                    return Err(Error("invalid_response"));
                }
                self.data.extend_from_slice(part);
                self.data.push(b'\n');
            }
            None
        };
        self.partial.clear();
        Ok(event)
    }
}

pub fn text_stream(res: Response) -> impl Stream<Item = Result<String, Error>> {
    async_stream::stream! {
        let mut bytes = res.bytes_stream();
        let mut sse = Sse::default();
        while let Some(chunk) = bytes.next().await {
            let Ok(chunk) = chunk else { break; };
            for line in chunk.split_inclusive(|b| *b == b'\n') {
                let value = match sse.push(line) {
                    Ok(Some(value)) => value,
                    Ok(None) => continue,
                    Err(err) => { yield Err(err); return; }
                };
                let (path, kind) = match value.get("type").and_then(Value::as_str) {
                    Some("message_stop") => return,
                    Some("error") => {
                        yield Err(Error(if quota(&value) { "quota" } else { "upstream_error" }));
                        return;
                    }
                    Some("content_block_start") => ("/content_block", "text"),
                    Some("content_block_delta") => ("/delta", "text_delta"),
                    _ => continue,
                };
                if let Some(block) = value.pointer(path).filter(|b| b.get("type").and_then(Value::as_str) == Some(kind)) {
                    match block.get("text").and_then(Value::as_str) {
                        Some(text) if !text.is_empty() => yield Ok(text.to_owned()),
                        Some(_) => {},
                        None => { yield Err(Error("invalid_response")); return; }
                    }
                }
            }
        }
        yield Err(Error("stream_interrupted"));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn browser_urls_allow_only_official_pages() {
        for url in [
            "https://other.test/dsh/authorize",
            "https://platform.deepseek.com@other.test/dsh/authorize",
            "https://platform.deepseek.com/dsh/authorize#x",
            "https://platform.deepseek.com/dsh/authorized",
        ] {
            assert!(browser_url(url, "/dsh/authorize").is_err(), "{url}");
        }
        assert_eq!(
            browser_url(
                "https://platform.deepseek.com/dsh/authorize?a=b",
                "/dsh/authorize"
            )
            .unwrap()
            .query(),
            Some("a=b")
        );
    }

    #[test]
    fn sse_parses_chunked_multiline_data_and_bounds_input() {
        let mut parser = Sse::default();
        assert!(parser.push(b"data: {\"type\":").unwrap().is_none());
        assert!(parser.push(b"\r\n").unwrap().is_none());
        assert!(parser.push(b"data: \"message_stop\"}\n").unwrap().is_none());
        assert_eq!(
            parser.push(b"\r\n").unwrap().unwrap()["type"],
            "message_stop"
        );
        assert_eq!(
            parser.push(&vec![b'x'; MAX_EVENT + 1]),
            Err(Error("invalid_response"))
        );
    }
}

//! `websearch` / `webfetch` — APP-side web tools (story C / PR-A, 事项 114).
//!
//! `websearch` forwards the query to the model gateway's `POST /v1/search`
//! (Bearer gateway key). The quota accounting lives on the gateway: the APP
//! adds no quota logic of its own and never sees the search budget. `webfetch`
//! fetches the target page directly from the network — it bypasses the gateway
//! entirely (costs no search credit, checks no gateway key) and is open to
//! every model source, gateway or custom; the gateway key is never sent to the
//! fetched site.
//!
//! Failure contract: every failure surfaces as a thrown error whose message is
//! a compact JSON payload `{"ok":false,"code":<stable code>,"message":
//! {"zh","en","ja"}}`. The agent loop records it as an error tool result, so
//! the model sees the fixed code plus the user-facing sentence in all three
//! app languages and quotes the one matching the conversation. Results are
//! never fabricated, failures are never worded as "no results found", and no
//! payload ever contains the gateway key.
//!
//! The code names are frozen for QA (any rename goes through the full-stack
//! developer); the user-facing sentences follow the PO's mapping table
//! (finalized 2026-12-29).

use std::future::Future;
use std::net::IpAddr;
use std::sync::LazyLock;
use std::time::Duration;

use async_trait::async_trait;
use futures_util::StreamExt;
use serde::Deserialize;
use serde_json::{json, Value};
use tokio_util::sync::CancellationToken;
use url::Url;

use pixie_pi::{AgentTool, ToolResult};

use crate::pixie_gateway;

/// `websearch` total budget: the gateway itself allows 10 s per search; 15 s
/// (15000 ms) leaves connect/TLS margin for the app's single attempt. When the
/// deadline fires here, the tool aborts locally and reports the frozen code
/// `search_timeout` — the same code and sentence a gateway-side 504
/// (`search_timeout`) gets; only the origin differs (app timer vs gateway
/// reply). QA drills this with the fake gateway's `hang` scenario, which
/// stalls 30 s so this timer is guaranteed to fire first.
const SEARCH_TIMEOUT_SECS: u64 = 15;
/// `webfetch` budget for the whole request (connect + response body read):
/// 20000 ms, then a local abort reporting `fetch_timeout`.
const FETCH_TIMEOUT_SECS: u64 = 20;
/// Hard cap on bytes read from a fetched page (~1 MB; larger pages are
/// truncated, which is a success with a note, not a failure).
const FETCH_MAX_BYTES: usize = 1024 * 1024;
/// Hard cap on characters handed to the model (24k; see [`cap_content`]).
const FETCH_MAX_CHARS: usize = 24_000;
/// The gateway caps queries at 400 characters (its provider rejects longer).
const SEARCH_MAX_QUERY_CHARS: usize = 400;
/// Redirect hops a fetch may take before giving up.
const MAX_REDIRECTS: usize = 5;

// Frozen error code names (QA builds its cases on these; renames must go
// through the full-stack developer).
const SEARCH_UNAVAILABLE: &str = "search_unavailable";
const SEARCH_RATE_LIMITED: &str = "search_rate_limited";
const SEARCH_QUOTA_EXHAUSTED: &str = "search_quota_exhausted";
const SEARCH_UPSTREAM_ERROR: &str = "search_upstream_error";
const SEARCH_TIMEOUT: &str = "search_timeout";
const SEARCH_NO_GATEWAY_KEY: &str = "search_no_gateway_key";
const SEARCH_NETWORK: &str = "search_network";
const FETCH_INVALID_URL: &str = "fetch_invalid_url";
const FETCH_FORBIDDEN_TARGET: &str = "fetch_forbidden_target";
const FETCH_NETWORK: &str = "fetch_network";
const FETCH_TIMEOUT: &str = "fetch_timeout";
const FETCH_HTTP_ERROR: &str = "fetch_http_error";
const FETCH_CONTENT_REJECTED: &str = "fetch_content_rejected";
const FETCH_EMPTY: &str = "fetch_empty";

/// One user-facing failure sentence in the three app languages. The tool
/// result carries all three; the model quotes the one matching the
/// conversation language.
struct Sentence {
    zh: &'static str,
    en: &'static str,
    ja: &'static str,
}

// The mapping-table sentences, verbatim from the PO (2026-12-29 定稿).
const S_SEARCH_UNAVAILABLE: Sentence = Sentence {
    zh: "联网功能当前不可用",
    en: "Web search is currently unavailable.",
    ja: "Web検索は現在利用できません。",
};
/// Shared by `search_rate_limited`, `search_upstream_error` and
/// `search_timeout` (the table gives them the same sentence).
const S_SEARCH_RETRY_LATER: Sentence = Sentence {
    zh: "本次搜索失败，稍后可重试",
    en: "This search failed. Please try again later.",
    ja: "検索に失敗しました。しばらくしてからもう一度お試しください。",
};
const S_QUOTA_MONTHLY: Sentence = Sentence {
    zh: "本月联网搜索额度已用完",
    en: "This month's web search quota has been used up.",
    ja: "今月のWeb検索枠を使い切りました。",
};
const S_QUOTA_DAILY: Sentence = Sentence {
    zh: "今日联网搜索额度已用完，明天可再用",
    en: "Today's web search quota has been used up. You can search again tomorrow.",
    ja: "本日のWeb検索枠を使い切りました。明日また利用できます。",
};
/// Category 7 (websearch only): no key at all, key disabled/expired, or the
/// key's model token quota gone — search stops with the key.
const S_NO_GATEWAY_KEY: Sentence = Sentence {
    zh: "联网需要网关钥匙，当前不可用。可改回网关模型、续期钥匙或等额度恢复后再试",
    en: "Web access needs a gateway key and is currently unavailable. Switch back \
         to the gateway model, renew the key, or try again after the quota recovers.",
    ja: "Webアクセスにはゲートウェイキーが必要で、現在利用できません。ゲートウェイモデルに\
         戻す、キーを更新する、または枠が回復してからもう一度お試しください。",
};
const S_SEARCH_NETWORK: Sentence = Sentence {
    zh: "本次搜索失败，可检查网络后重试",
    en: "This search failed. Check the network connection and try again.",
    ja: "検索に失敗しました。ネットワークを確認してもう一度お試しください。",
};
const S_FETCH_INVALID_URL: Sentence = Sentence {
    zh: "无法抓取该网页：链接无效",
    en: "Cannot fetch this page: the link is invalid.",
    ja: "このページは取得できません：リンクが無効です。",
};
const S_FETCH_FORBIDDEN: Sentence = Sentence {
    zh: "无法抓取该网页：该地址不允许抓取",
    en: "Cannot fetch this page: this address is not allowed.",
    ja: "このページは取得できません：このアドレスは許可されていません。",
};
const S_FETCH_NETWORK: Sentence = Sentence {
    zh: "抓取网页失败，可检查网络后重试",
    en: "Fetching the page failed. Check the network connection and try again.",
    ja: "ページの取得に失敗しました。ネットワークを確認してもう一度お試しください。",
};
const S_FETCH_TIMEOUT: Sentence = Sentence {
    zh: "抓取网页超时，稍后可重试",
    en: "Fetching the page timed out. Please try again later.",
    ja: "ページの取得がタイムアウトしました。しばらくしてからもう一度お試しください。",
};
const S_FETCH_CONTENT: Sentence = Sentence {
    zh: "该地址不是可读的网页",
    en: "The page was fetched but is not readable web content.",
    ja: "このアドレスは読み取れるウェブページではありません。",
};
const S_FETCH_EMPTY: Sentence = Sentence {
    zh: "该网页没有可返回的正文",
    en: "This page has no content to return.",
    ja: "このページには返せる本文がありません。",
};

/// Build the fixed failure payload for a code + sentence pair.
fn failure_json(code: &str, s: &Sentence) -> String {
    json!({
        "ok": false,
        "code": code,
        "message": { "zh": s.zh, "en": s.en, "ja": s.ja },
    })
    .to_string()
}

/// Surface a failure as the thrown error: the agent loop records thrown
/// errors as error tool results, so the payload above reaches the model and
/// the transcript marks the tool step as failed.
fn bail_failure(code: &str, s: &Sentence) -> anyhow::Error {
    anyhow::anyhow!(failure_json(code, s))
}

/// `fetch_http_error` interpolates the status into all three sentences.
fn fetch_http_error_payload(status: u16) -> anyhow::Error {
    anyhow::anyhow!(json!({
        "ok": false,
        "code": FETCH_HTTP_ERROR,
        "message": {
            "zh": format!("目标网页返回了 HTTP {status}，无法抓取"),
            "en": format!("The target page returned HTTP {status} and cannot be fetched."),
            "ja": format!("対象のページが HTTP {status} を返したため、取得できません。"),
        },
    })
    .to_string())
}

/// Compile-time-only QA hook (debug packages only). Local test builds set
/// `PIXIE_GATEWAY_*` to point at the fake gateway service (see
/// `docs/local-gateway-test-build.md`); in exactly those builds the webfetch
/// deny list additionally allows 10.0.2.2 — the Android emulator's alias for
/// the host machine — so QA can exercise the fetch error paths against a
/// local server. The default deny list itself covers 10.0.2.2 (it sits inside
/// 10.0.0.0/8) and every other intranet range stays denied in all builds.
/// Production builds compile with neither variable set (the release workflow
/// asserts this), so the hook cannot ship.
const FAKE_GATEWAY_BUILD: bool = option_env!("PIXIE_GATEWAY_PRIMARY_URL").is_some()
    || option_env!("PIXIE_GATEWAY_FALLBACK_URL").is_some();

/// The one host the debug hook lifts, and only when [`FAKE_GATEWAY_BUILD`].
fn emulator_debug_allow(debug_build: bool, ip: IpAddr) -> bool {
    debug_build && ip == IpAddr::V4(std::net::Ipv4Addr::new(10, 0, 2, 2))
}

/// The intranet / loopback deny set: 0.0.0.0/8, 10.0.0.0/8, 127.0.0.0/8,
/// 169.254.0.0/16 (link-local, includes the cloud-metadata address),
/// 172.16.0.0/12, 192.168.0.0/16, ::1, ::, fc00::/7 and fe80::/10, with
/// IPv4-mapped IPv6 unwrapped first.
fn is_private_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            o[0] == 0
                || o[0] == 10
                || o[0] == 127
                || (o[0] == 169 && o[1] == 254)
                || (o[0] == 172 && (16..=31).contains(&o[1]))
                || (o[0] == 192 && o[1] == 168)
        }
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() {
                return is_private_ip(IpAddr::V4(v4));
            }
            let s = v6.segments();
            v6.is_loopback()
                || v6.is_unspecified()
                || (s[0] & 0xfe00) == 0xfc00
                || (s[0] & 0xffc0) == 0xfe80
        }
    }
}

/// Whether a concrete IP may be fetched. Split from [`is_private_ip`] so the
/// debug-hook logic is testable in both builds (see the tripwire note in the
/// tests).
fn host_ip_allowed(ip: IpAddr) -> bool {
    !emulator_debug_allow(FAKE_GATEWAY_BUILD, ip) && !is_private_ip(ip)
}

/// Outcome of screening a fetch target's host string (no DNS involved yet).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TargetCheck {
    Allowed,
    Denied,
    NeedDns,
}

/// Screen a host string: loopback names and literal intranet IPs are denied
/// outright; a name is left for the caller to resolve (the resolved addresses
/// go through [`host_ip_allowed`] too, so a domain that resolves to an
/// intranet IP is refused just like a literal one).
fn classify_host(host: &str) -> TargetCheck {
    let host = host.trim_end_matches('.').to_ascii_lowercase();
    if host == "localhost" || host.ends_with(".localhost") {
        return TargetCheck::Denied;
    }
    match host.parse::<IpAddr>() {
        Ok(ip) => {
            if host_ip_allowed(ip) {
                TargetCheck::Allowed
            } else {
                TargetCheck::Denied
            }
        }
        Err(_) => TargetCheck::NeedDns,
    }
}

/// Marker error carried by redirects whose target the screening refused; lets
/// the send-error classifier tell "redirect to a forbidden target" (its own
/// frozen class) apart from ordinary network trouble (network class).
#[derive(Debug)]
struct ForbiddenRedirect;

impl std::fmt::Display for ForbiddenRedirect {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("redirect target is not allowed")
    }
}

impl std::error::Error for ForbiddenRedirect {}

fn source_chain_has_forbidden_redirect(e: &dyn std::error::Error) -> bool {
    let mut src = e.source();
    while let Some(s) = src {
        if s.downcast_ref::<ForbiddenRedirect>().is_some() {
            return true;
        }
        src = s.source();
    }
    false
}

/// Re-screen redirects hop by hop: scheme and literal host per hop (the DNS
/// screening covered the first hop; a later hop's hostname is not re-resolved
/// here because the redirect hook is synchronous).
fn screening_redirect_policy() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|attempt| {
        if attempt.previous().len() >= MAX_REDIRECTS {
            return attempt.error("too many redirects");
        }
        let url = attempt.url();
        let scheme_ok = url.scheme() == "http" || url.scheme() == "https";
        let host_ok = url
            .host_str()
            .is_some_and(|h| classify_host(h) != TargetCheck::Denied);
        if !scheme_ok || !host_ok {
            return attempt.error(ForbiddenRedirect);
        }
        attempt.follow()
    })
}

const USER_AGENT: &str = concat!(
    "Pixie/",
    env!("CARGO_PKG_VERSION"),
    " (+https://github.com/pixie-agent/pixie-app)"
);

static SEARCH_CLIENT: LazyLock<reqwest::Client> = LazyLock::new(|| {
    reqwest::Client::builder()
        .user_agent(USER_AGENT)
        .build()
        .unwrap_or_else(|_| reqwest::Client::new())
});

static FETCH_CLIENT: LazyLock<reqwest::Client> = LazyLock::new(|| {
    reqwest::Client::builder()
        .user_agent(USER_AGENT)
        .redirect(screening_redirect_policy())
        .build()
        .unwrap_or_else(|_| reqwest::Client::new())
});

/// Run `fut` under the tool's cancellation token and a deadline. Timing out
/// is a mapped failure (the caller words it); cancellation stays a plain
/// "aborted" like every other tool.
async fn with_deadline<T>(
    cancel: CancellationToken,
    secs: u64,
    fut: impl Future<Output = anyhow::Result<T>>,
    timeout_error: impl FnOnce() -> anyhow::Error,
) -> anyhow::Result<T> {
    tokio::select! {
        _ = cancel.cancelled() => Err(anyhow::anyhow!("tool call aborted")),
        res = fut => res,
        _ = tokio::time::sleep(Duration::from_secs(secs)) => Err(timeout_error()),
    }
}

/// Read the response body with a hard byte cap. Returns `(bytes, truncated)`;
/// a truncated body is still a complete value for the caller (the fetch tool
/// notes the truncation instead of failing).
async fn read_body_capped(
    response: reqwest::Response,
    cap: usize,
) -> anyhow::Result<(Vec<u8>, bool)> {
    let mut stream = response.bytes_stream();
    let mut buf: Vec<u8> = Vec::new();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk?;
        let room = cap.saturating_sub(buf.len());
        if room == 0 {
            return Ok((buf, true));
        }
        let take = room.min(chunk.len());
        buf.extend_from_slice(&chunk[..take]);
        if take < chunk.len() {
            return Ok((buf, true));
        }
    }
    Ok((buf, false))
}

// ---------------------------------------------------------------------------
// websearch
// ---------------------------------------------------------------------------

pub struct WebSearchTool;

#[derive(Debug, Deserialize)]
struct WebSearchInput {
    #[serde(default)]
    query: Option<String>,
}

/// The gateway caps queries at 400 characters (its provider rejects longer);
/// cap here so an over-long query never turns into a gateway 400. If the
/// gateway still answers 400 (`SEARCH_INVALID_PARAMS`), that falls through to
/// the generic `search_upstream_error` failure (see
/// [`classify_search_failure`]).
fn cap_query(query: String) -> String {
    query.chars().take(SEARCH_MAX_QUERY_CHARS).collect()
}

/// Parse a successful gateway reply (`normalizeSearchResults` shape:
/// `{"query","results":[{"title","url","snippet",...}],...}`) into the model
/// payload. An empty results array is an honest success — the provider found
/// nothing — and is never worded as a failure.
fn parse_search_success(query: &str, body: &str) -> anyhow::Result<ToolResult> {
    let parsed: Value = serde_json::from_str(body.trim())
        .map_err(|_| bail_failure(SEARCH_UPSTREAM_ERROR, &S_SEARCH_RETRY_LATER))?;
    let mut results = Vec::new();
    if let Some(arr) = parsed.get("results").and_then(Value::as_array) {
        for r in arr {
            results.push(json!({
                "title": r.get("title").and_then(Value::as_str).unwrap_or_default(),
                "url": r.get("url").and_then(Value::as_str).unwrap_or_default(),
                "snippet": r
                    .get("snippet")
                    .and_then(Value::as_str)
                    .or_else(|| r.get("content").and_then(Value::as_str))
                    .unwrap_or_default(),
            }));
        }
    }
    let payload = json!({ "ok": true, "query": query, "results": results });
    Ok(ToolResult::text(payload.to_string()))
}

/// Read the gateway's error envelope: `{"error":{"code":...,"message":...}}`.
/// Codes arrive uppercase (`SEARCH_QUOTA_EXHAUSTED`); normalize by lowercasing
/// and dropping the `search_` prefix so both wire shapes match.
fn wire_error_code(body: &str) -> Option<String> {
    let v: Value = serde_json::from_str(body.trim()).ok()?;
    let code = v.get("error")?.get("code")?.as_str()?.to_lowercase();
    Some(code.strip_prefix("search_").unwrap_or(&code).to_string())
}

fn wire_error_field(body: &str, field: &str) -> Option<String> {
    let v: Value = serde_json::from_str(body.trim()).ok()?;
    v.get("error")?.get(field)?.as_str().map(str::to_string)
}

/// Which quota sentence a `search_quota_exhausted` refusal gets: prefer an
/// explicit `detail` field (the mapping table's `detail=monthly|daily`), then
/// sniff the message; anything unrecognised falls to the monthly wording.
fn quota_variant_is_daily(body: &str) -> bool {
    let detail = wire_error_field(body, "detail").unwrap_or_default();
    if detail.to_ascii_lowercase().contains("daily") {
        return true;
    }
    if detail.to_ascii_lowercase().contains("monthly") {
        return false;
    }
    let msg = wire_error_field(body, "message").unwrap_or_default();
    msg.to_ascii_lowercase().contains("daily") || msg.to_ascii_lowercase().contains("key")
}

/// Map a non-2xx gateway reply to its frozen failure class.
fn classify_search_failure(status: u16, body: &str) -> anyhow::Error {
    let wire = wire_error_code(body);
    match status {
        // Route not deployed on this gateway.
        404 => bail_failure(SEARCH_UNAVAILABLE, &S_SEARCH_UNAVAILABLE),
        // Key disabled / expired (the local "no key at all" case is handled
        // before the request is built).
        401 | 403 => bail_failure(SEARCH_NO_GATEWAY_KEY, &S_NO_GATEWAY_KEY),
        429 => classify_search_429(wire.as_deref(), body),
        // Gateway has no search key configured.
        503 => bail_failure(SEARCH_UNAVAILABLE, &S_SEARCH_UNAVAILABLE),
        504 => bail_failure(SEARCH_TIMEOUT, &S_SEARCH_RETRY_LATER),
        502 => bail_failure(SEARCH_UPSTREAM_ERROR, &S_SEARCH_RETRY_LATER),
        // 400 (bad query, e.g. a `SEARCH_INVALID_PARAMS` that slips past the
        // client-side 400-character cap) and anything else: generic search
        // failure.
        _ => bail_failure(SEARCH_UPSTREAM_ERROR, &S_SEARCH_RETRY_LATER),
    }
}

/// A 429 can mean three different things: the search provider is rate
/// limited, the search quota is exhausted (monthly budget / daily per-key
/// cap) — both carry a `SEARCH_*` code — or the key's model token quota is
/// gone, which the gateway answers as a plain 429 (`rate_limit_error`, no
/// search code): category 7, search stops with the key.
fn classify_search_429(wire: Option<&str>, body: &str) -> anyhow::Error {
    match wire {
        Some("provider_rate_limited") => bail_failure(SEARCH_RATE_LIMITED, &S_SEARCH_RETRY_LATER),
        Some("quota_exhausted") => {
            if quota_variant_is_daily(body) {
                bail_failure(SEARCH_QUOTA_EXHAUSTED, &S_QUOTA_DAILY)
            } else {
                bail_failure(SEARCH_QUOTA_EXHAUSTED, &S_QUOTA_MONTHLY)
            }
        }
        // Plain 429 without a search code: the key's model quota is exhausted.
        None => bail_failure(SEARCH_NO_GATEWAY_KEY, &S_NO_GATEWAY_KEY),
        // A search code we don't recognise yet: generic search failure.
        Some(_) => bail_failure(SEARCH_RATE_LIMITED, &S_SEARCH_RETRY_LATER),
    }
}

#[async_trait]
impl AgentTool for WebSearchTool {
    fn name(&self) -> &str {
        "websearch"
    }
    fn description(&self) -> &str {
        "Search the web for current information. Returns up to 5 results with \
         title, URL and snippet. Use it for facts you are unsure of, recent \
         events, or whenever the user asks to look something up online. \
         Subject to the gateway's search quota; failures return a structured \
         error carrying a user-facing message — quote it, never invent results."
    }
    fn input_schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "query": { "type": "string", "description": "The search query" }
            },
            "required": ["query"]
        })
    }

    async fn execute(&self, args: Value, cancel: CancellationToken) -> anyhow::Result<ToolResult> {
        let input: WebSearchInput = serde_json::from_value(args)?;
        let query = input
            .query
            .map(|q| q.trim().to_string())
            .unwrap_or_default();
        if query.is_empty() {
            anyhow::bail!("websearch requires a non-empty 'query' parameter");
        }
        let query = cap_query(query);

        // Key and address are read at execution time (never cached at
        // construction) so a renewed or swapped key takes effect at once.
        let Some(gw) = pixie_gateway::current() else {
            return Err(bail_failure(SEARCH_NO_GATEWAY_KEY, &S_NO_GATEWAY_KEY));
        };

        let request = SEARCH_CLIENT
            .post(format!("{}/v1/search", gw.url))
            .bearer_auth(&gw.key)
            .json(&json!({ "query": query }));

        let response = with_deadline(
            cancel,
            SEARCH_TIMEOUT_SECS,
            async {
                request
                    .send()
                    .await
                    .map_err(|_| bail_failure(SEARCH_NETWORK, &S_SEARCH_NETWORK))
            },
            || bail_failure(SEARCH_TIMEOUT, &S_SEARCH_RETRY_LATER),
        )
        .await?;

        let status = response.status();
        let (body, _) = read_body_capped(response, FETCH_MAX_BYTES)
            .await
            .map_err(|_| bail_failure(SEARCH_NETWORK, &S_SEARCH_NETWORK))?;
        let body = String::from_utf8_lossy(&body);

        if status.is_success() {
            return parse_search_success(&query, &body);
        }
        Err(classify_search_failure(status.as_u16(), &body))
    }
}

// ---------------------------------------------------------------------------
// webfetch
// ---------------------------------------------------------------------------

pub struct WebFetchTool;

#[derive(Debug, Deserialize)]
struct WebFetchInput {
    #[serde(default)]
    url: Option<String>,
}

/// Validate the raw URL string: must parse, be http(s) and carry a host.
/// Anything else is `fetch_invalid_url`.
fn validate_fetch_url(raw: &str) -> Result<Url, anyhow::Error> {
    let invalid = || bail_failure(FETCH_INVALID_URL, &S_FETCH_INVALID_URL);
    let url = Url::parse(raw.trim()).map_err(|_| invalid())?;
    if url.scheme() != "http" && url.scheme() != "https" {
        return Err(invalid());
    }
    if url.host_str().is_none() {
        return Err(invalid());
    }
    Ok(url)
}

/// The content-type whitelist (PO list) plus the `+json` suffix convention
/// (e.g. `application/ld+json`). The media type is taken before any `;`
/// parameters and compared lowercase.
fn content_type_mime(value: &str) -> Option<String> {
    let raw = value.split(';').next().unwrap_or("");
    let mime = raw.trim().to_ascii_lowercase();
    if mime.is_empty() {
        None
    } else {
        Some(mime)
    }
}

fn content_type_allowed(mime: &str) -> bool {
    matches!(
        mime,
        "text/html" | "text/plain" | "application/json" | "application/xhtml+xml"
    ) || mime.ends_with("+json")
}

/// Cap the decoded body at [`FETCH_MAX_CHARS`] characters and mark whether
/// the caller must note a truncation (either the byte cap or the char cap hit).
fn cap_content(text: &str, byte_truncated: bool) -> (String, bool) {
    let total = text.chars().count();
    let mut content: String = text.chars().take(FETCH_MAX_CHARS).collect();
    let truncated = byte_truncated || total > FETCH_MAX_CHARS;
    if truncated {
        content.push_str(&format!(
            "\n\n[已截断 / truncated: only the first {FETCH_MAX_CHARS} characters are shown]"
        ));
    }
    (content, truncated)
}

#[async_trait]
impl AgentTool for WebFetchTool {
    fn name(&self) -> &str {
        "webfetch"
    }
    fn description(&self) -> &str {
        "Fetch a web page by URL and return its body as text (up to about \
         24000 characters; longer pages are truncated and the result says \
         so). http/https only; loopback and intranet addresses are refused. \
         Use it to read a websearch result in full or to open a link the user \
         shares. Works with every model source (gateway model or custom) and \
         does not use the search quota."
    }
    fn input_schema(&self) -> Value {
        json!({
            "type": "object",
            "properties": {
                "url": { "type": "string", "description": "The http(s) URL to fetch" }
            },
            "required": ["url"]
        })
    }

    async fn execute(&self, args: Value, cancel: CancellationToken) -> anyhow::Result<ToolResult> {
        let input: WebFetchInput = serde_json::from_value(args)?;
        let raw = input.url.map(|u| u.trim().to_string()).unwrap_or_default();
        if raw.is_empty() {
            anyhow::bail!("webfetch requires a 'url' parameter");
        }

        // 1) URL shape first: an invalid link is reported as such.
        let url = validate_fetch_url(&raw)?;
        let host = url.host_str().unwrap_or_default().to_string();
        let port = url.port_or_known_default().unwrap_or(0);

        // 2) No key gate here (PO 2026-12-29: webfetch is open to every model
        // source — gateway or custom — and uses no search budget), and no
        // Authorization header on the request: the gateway key, if any, is
        // never sent to the fetched site.

        // 3) Target screening: literal loopback/intranet hosts are denied
        // outright; a name is resolved and every resolved address must be
        // allowed (a domain resolving to an intranet IP is refused too).
        match classify_host(&host) {
            TargetCheck::Denied => {
                return Err(bail_failure(FETCH_FORBIDDEN_TARGET, &S_FETCH_FORBIDDEN));
            }
            TargetCheck::NeedDns => match tokio::net::lookup_host((host.as_str(), port)).await {
                Err(_) => return Err(bail_failure(FETCH_NETWORK, &S_FETCH_NETWORK)),
                Ok(mut addrs) => {
                    if !addrs.all(|a| host_ip_allowed(a.ip())) {
                        return Err(bail_failure(FETCH_FORBIDDEN_TARGET, &S_FETCH_FORBIDDEN));
                    }
                }
            },
            TargetCheck::Allowed => {}
        }

        // 4) GET under the 20 s budget; send errors are classified (a refused
        // redirect hop keeps its own frozen class).
        let response = with_deadline(
            cancel,
            FETCH_TIMEOUT_SECS,
            async {
                FETCH_CLIENT
                    .get(url.clone())
                    .send()
                    .await
                    .map_err(classify_fetch_send_error)
            },
            || bail_failure(FETCH_TIMEOUT, &S_FETCH_TIMEOUT),
        )
        .await?;

        // 5) A non-2xx target is its own class, status in the sentence.
        let status = response.status();
        if !status.is_success() {
            return Err(fetch_http_error_payload(status.as_u16()));
        }

        // 6) Content-type whitelist, before reading the body.
        let mime_allowed = response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .and_then(content_type_mime)
            .is_some_and(|m| content_type_allowed(&m));
        if !mime_allowed {
            return Err(bail_failure(FETCH_CONTENT_REJECTED, &S_FETCH_CONTENT));
        }

        // 7) Body: at most ~1 MB, decoded lossily. Nothing usable is its own
        // class; otherwise cap the characters and note any truncation.
        let (bytes, byte_truncated) = read_body_capped(response, FETCH_MAX_BYTES)
            .await
            .map_err(|_| bail_failure(FETCH_NETWORK, &S_FETCH_NETWORK))?;
        let text = String::from_utf8_lossy(&bytes);
        if text.trim().is_empty() {
            return Err(bail_failure(FETCH_EMPTY, &S_FETCH_EMPTY));
        }
        let (content, _truncated) = cap_content(&text, byte_truncated);
        Ok(ToolResult::text(format!("URL: {url}\n\n{content}")))
    }
}

fn classify_fetch_send_error(e: reqwest::Error) -> anyhow::Error {
    if source_chain_has_forbidden_redirect(&e) {
        bail_failure(FETCH_FORBIDDEN_TARGET, &S_FETCH_FORBIDDEN)
    } else {
        // DNS failure, refused connection, redirect loop, TLS trouble…
        bail_failure(FETCH_NETWORK, &S_FETCH_NETWORK)
    }
}

#[cfg(test)]
mod tests {
    use pixie_pi::ai::types::ToolResultContent;

    use super::*;

    fn assert_code(err: anyhow::Error, code: &str) {
        let text = err.to_string();
        let v: Value = serde_json::from_str(&text).expect("payload is JSON");
        assert_eq!(v["code"], code, "{text}");
        assert_eq!(v["ok"], false, "{text}");
    }

    fn payload_text(result: &ToolResult) -> String {
        match result.content.first() {
            Some(ToolResultContent::Text { text }) => text.clone(),
            other => panic!("expected text content, got {other:?}"),
        }
    }

    #[test]
    fn every_frozen_code_has_three_nonempty_sentences() {
        let pairs: Vec<(&str, Sentence)> = vec![
            (SEARCH_UNAVAILABLE, S_SEARCH_UNAVAILABLE),
            (SEARCH_RATE_LIMITED, S_SEARCH_RETRY_LATER),
            (SEARCH_QUOTA_EXHAUSTED, S_QUOTA_MONTHLY),
            (SEARCH_QUOTA_EXHAUSTED, S_QUOTA_DAILY),
            (SEARCH_UPSTREAM_ERROR, S_SEARCH_RETRY_LATER),
            (SEARCH_TIMEOUT, S_SEARCH_RETRY_LATER),
            (SEARCH_NO_GATEWAY_KEY, S_NO_GATEWAY_KEY),
            (SEARCH_NETWORK, S_SEARCH_NETWORK),
            (FETCH_INVALID_URL, S_FETCH_INVALID_URL),
            (FETCH_FORBIDDEN_TARGET, S_FETCH_FORBIDDEN),
            (FETCH_NETWORK, S_FETCH_NETWORK),
            (FETCH_TIMEOUT, S_FETCH_TIMEOUT),
            (FETCH_CONTENT_REJECTED, S_FETCH_CONTENT),
            (FETCH_EMPTY, S_FETCH_EMPTY),
        ];
        for (code, s) in pairs {
            assert!(!s.zh.is_empty(), "{code} zh");
            assert!(!s.en.is_empty(), "{code} en");
            assert!(!s.ja.is_empty(), "{code} ja");
            let payload = failure_json(code, &s);
            let v: Value = serde_json::from_str(&payload).unwrap();
            assert_eq!(v["ok"], false);
            assert_eq!(v["code"], code);
            assert_eq!(v["message"]["zh"], s.zh);
            assert_eq!(v["message"]["en"], s.en);
            assert_eq!(v["message"]["ja"], s.ja);
        }
    }

    #[test]
    fn sentences_match_the_po_finalized_wording() {
        assert_eq!(S_SEARCH_UNAVAILABLE.zh, "联网功能当前不可用");
        assert_eq!(S_SEARCH_RETRY_LATER.zh, "本次搜索失败，稍后可重试");
        assert_eq!(S_QUOTA_MONTHLY.zh, "本月联网搜索额度已用完");
        assert_eq!(S_QUOTA_DAILY.zh, "今日联网搜索额度已用完，明天可再用");
        assert_eq!(
            S_NO_GATEWAY_KEY.zh,
            "联网需要网关钥匙，当前不可用。可改回网关模型、续期钥匙或等额度恢复后再试"
        );
        assert_eq!(S_SEARCH_NETWORK.zh, "本次搜索失败，可检查网络后重试");
        assert_eq!(S_FETCH_INVALID_URL.zh, "无法抓取该网页：链接无效");
        assert_eq!(S_FETCH_FORBIDDEN.zh, "无法抓取该网页：该地址不允许抓取");
        assert_eq!(S_FETCH_NETWORK.zh, "抓取网页失败，可检查网络后重试");
        assert_eq!(S_FETCH_TIMEOUT.zh, "抓取网页超时，稍后可重试");
        assert_eq!(S_FETCH_CONTENT.zh, "该地址不是可读的网页");
        assert_eq!(S_FETCH_EMPTY.zh, "该网页没有可返回的正文");
    }

    #[test]
    fn payloads_never_carry_gateway_material() {
        // A gateway error body that (hypothetically) echoes key material must
        // not leak into the payload: the classifier only reads code/detail.
        let body = r#"{"error":{"type":"rate_limit_error","code":"SEARCH_PROVIDER_RATE_LIMITED","message":"quota gone for gw_super_secret_key"}}"#;
        let text = classify_search_failure(429, body).to_string();
        assert!(!text.contains("gw_super_secret_key"), "{text}");
        assert!(!text.contains("quota gone"), "{text}");
    }

    #[test]
    fn search_status_codes_map_to_frozen_classes() {
        assert_code(classify_search_failure(404, ""), SEARCH_UNAVAILABLE);
        assert_code(classify_search_failure(503, ""), SEARCH_UNAVAILABLE);
        assert_code(classify_search_failure(502, ""), SEARCH_UPSTREAM_ERROR);
        assert_code(classify_search_failure(500, ""), SEARCH_UPSTREAM_ERROR);
        assert_code(classify_search_failure(504, ""), SEARCH_TIMEOUT);
        assert_code(classify_search_failure(401, ""), SEARCH_NO_GATEWAY_KEY);
        assert_code(classify_search_failure(403, ""), SEARCH_NO_GATEWAY_KEY);
        assert_code(
            classify_search_failure(400, r#"{"error":{"code":"SEARCH_INVALID_PARAMS"}}"#),
            SEARCH_UPSTREAM_ERROR,
        );
    }

    #[test]
    fn local_search_timeout_and_gateway_504_share_code_and_sentence() {
        // The app-side 15 s abort and a gateway-side 504 land on the same
        // frozen code and sentence; only the origin differs (local timer vs
        // gateway reply). QA drills the local side with the fake gateway's
        // `hang` scenario.
        let local = bail_failure(SEARCH_TIMEOUT, &S_SEARCH_RETRY_LATER).to_string();
        let remote = classify_search_failure(504, "").to_string();
        assert_eq!(local, remote);
        assert!(local.contains("\"code\":\"search_timeout\""));
        assert!(local.contains(S_SEARCH_RETRY_LATER.zh));
    }

    #[test]
    fn search_429_wire_codes_split_the_quota_shapes() {
        assert_code(
            classify_search_failure(
                429,
                r#"{"error":{"code":"SEARCH_PROVIDER_RATE_LIMITED","message":"Search provider is rate limited; retry later"}}"#,
            ),
            SEARCH_RATE_LIMITED,
        );
        // Monthly variant: budget wording, monthly sentence.
        let err = classify_search_failure(
            429,
            r#"{"error":{"code":"SEARCH_QUOTA_EXHAUSTED","message":"Monthly search budget exhausted; availability restores after a gateway-side budget increase or the month rolls over"}}"#,
        );
        assert_code(err, SEARCH_QUOTA_EXHAUSTED);
        let err = classify_search_failure(
            429,
            r#"{"error":{"code":"SEARCH_QUOTA_EXHAUSTED","message":"Monthly search budget exhausted; availability restores after a gateway-side budget increase or the month rolls over"}}"#,
        );
        assert!(err.to_string().contains(S_QUOTA_MONTHLY.zh));
        // Daily variant: per-key wording, daily sentence.
        let err = classify_search_failure(
            429,
            r#"{"error":{"code":"SEARCH_QUOTA_EXHAUSTED","message":"This key reached its daily search limit"}}"#,
        );
        assert!(err.to_string().contains(S_QUOTA_DAILY.zh));
        // Model token quota gone: plain 429, no search code → the no-key
        // sentence (category 7).
        assert_code(
            classify_search_failure(
                429,
                r#"{"error":{"type":"rate_limit_error","message":"这把钥匙的额度用完了"}}"#,
            ),
            SEARCH_NO_GATEWAY_KEY,
        );
        // Any plain 429 without a search code is category 7.
        assert_code(classify_search_failure(429, "{}"), SEARCH_NO_GATEWAY_KEY);
        // An unrecognised search code falls back to rate limited.
        assert_code(
            classify_search_failure(429, r#"{"error":{"code":"SEARCH_SOMETHING_NEW"}}"#),
            SEARCH_RATE_LIMITED,
        );
    }

    #[test]
    fn quota_variant_prefers_detail_then_sniffs_the_message() {
        assert!(!quota_variant_is_daily(
            r#"{"error":{"code":"SEARCH_QUOTA_EXHAUSTED","detail":"monthly","message":"This key reached its daily search limit"}}"#,
        ));
        assert!(quota_variant_is_daily(
            r#"{"error":{"code":"SEARCH_QUOTA_EXHAUSTED","detail":"daily"}}"#,
        ));
        assert!(quota_variant_is_daily(
            r#"{"error":{"code":"SEARCH_QUOTA_EXHAUSTED","message":"This key reached its daily search limit"}}"#,
        ));
        assert!(!quota_variant_is_daily(
            r#"{"error":{"code":"SEARCH_QUOTA_EXHAUSTED","message":"Monthly search budget exhausted"}}"#,
        ));
    }

    #[test]
    fn search_success_payload_keeps_results_and_survives_empty() {
        let body = r#"{"query":"q","results":[{"title":"T","url":"https://a","snippet":"s","content":null,"score":null}],"provider":"tavily","credits_used":1}"#;
        let result = parse_search_success("q", body).unwrap();
        let text = payload_text(&result);
        let v: Value = serde_json::from_str(&text).unwrap();
        assert_eq!(v["ok"], true);
        assert_eq!(v["query"], "q");
        assert_eq!(v["results"][0]["title"], "T");
        assert_eq!(v["results"][0]["url"], "https://a");
        assert_eq!(v["results"][0]["snippet"], "s");

        // Empty results is an honest success.
        let result = parse_search_success("q", r#"{"results":[]}"#).unwrap();
        let v: Value = serde_json::from_str(&payload_text(&result)).unwrap();
        assert_eq!(v["ok"], true);
        assert_eq!(v["results"].as_array().unwrap().len(), 0);

        // Malformed body → generic upstream failure.
        assert_code(
            parse_search_success("q", "not json at all").unwrap_err(),
            SEARCH_UPSTREAM_ERROR,
        );
    }

    #[test]
    fn wire_codes_normalize_case_and_prefix() {
        assert_eq!(
            wire_error_code(r#"{"error":{"code":"SEARCH_QUOTA_EXHAUSTED"}}"#).as_deref(),
            Some("quota_exhausted")
        );
        assert_eq!(
            wire_error_code(r#"{"error":{"code":"quota_exhausted"}}"#).as_deref(),
            Some("quota_exhausted")
        );
        assert_eq!(wire_error_code("{}"), None);
        assert_eq!(wire_error_code("not json"), None);
    }

    #[test]
    fn literal_intranet_targets_are_denied() {
        assert!(matches!(classify_host("localhost"), TargetCheck::Denied));
        assert!(matches!(classify_host("LOCALHOST."), TargetCheck::Denied));
        assert!(matches!(
            classify_host("sub.localhost"),
            TargetCheck::Denied
        ));
        assert!(matches!(classify_host("127.0.0.1"), TargetCheck::Denied));
        assert!(matches!(classify_host("10.0.2.2"), TargetCheck::Denied));
        assert!(matches!(classify_host("10.1.2.3"), TargetCheck::Denied));
        assert!(matches!(classify_host("192.168.1.10"), TargetCheck::Denied));
        assert!(matches!(classify_host("172.16.0.1"), TargetCheck::Denied));
        assert!(matches!(
            classify_host("172.31.255.255"),
            TargetCheck::Denied
        ));
        assert!(matches!(
            classify_host("169.254.169.254"),
            TargetCheck::Denied
        ));
        assert!(matches!(classify_host("::1"), TargetCheck::Denied));
        assert!(matches!(
            classify_host("::ffff:127.0.0.1"),
            TargetCheck::Denied
        ));
        assert!(matches!(classify_host("fd00::1"), TargetCheck::Denied));
        assert!(matches!(classify_host("fe80::1"), TargetCheck::Denied));
        assert!(matches!(classify_host("example.com"), TargetCheck::NeedDns));
        assert!(matches!(classify_host("8.8.8.8"), TargetCheck::Allowed));
        assert!(matches!(classify_host("172.32.0.1"), TargetCheck::Allowed));
    }

    #[test]
    fn emulator_hook_only_lifts_one_host_and_only_in_debug_builds() {
        let host = IpAddr::V4(std::net::Ipv4Addr::new(10, 0, 2, 2));
        assert!(!emulator_debug_allow(false, host));
        assert!(emulator_debug_allow(true, host));
        assert!(!emulator_debug_allow(
            true,
            IpAddr::V4(std::net::Ipv4Addr::new(10, 0, 2, 3))
        ));
        assert!(!emulator_debug_allow(
            true,
            IpAddr::V4(std::net::Ipv4Addr::new(192, 168, 1, 1))
        ));
        // In the default (production/CI) build the deny list covers 10.0.2.2
        // via the 10.0.0.0/8 rule. Like the gateway-address tripwire test,
        // building the tests with PIXIE_GATEWAY_* set turns this red on
        // purpose, so a test build can never be mistaken for production.
        assert!(!emulator_debug_allow(FAKE_GATEWAY_BUILD, host));
        assert!(is_private_ip(host));
    }

    #[test]
    fn fetch_url_validation() {
        assert_code(
            validate_fetch_url("ftp://example.com/x").unwrap_err(),
            FETCH_INVALID_URL,
        );
        assert_code(
            validate_fetch_url("not a url").unwrap_err(),
            FETCH_INVALID_URL,
        );
        assert_code(
            validate_fetch_url("http://").unwrap_err(),
            FETCH_INVALID_URL,
        );
        assert!(validate_fetch_url("https://example.com/a?b=c").is_ok());
        assert!(validate_fetch_url("http://example.com:8443/x").is_ok());
    }

    #[test]
    fn content_type_whitelist() {
        assert!(content_type_allowed("text/html"));
        assert!(content_type_allowed("text/plain"));
        assert!(content_type_allowed("application/json"));
        assert!(content_type_allowed("application/xhtml+xml"));
        assert!(content_type_allowed("application/ld+json"));
        assert!(!content_type_allowed("image/png"));
        assert!(!content_type_allowed("application/pdf"));
        assert!(!content_type_allowed("text/css"));
        assert!(!content_type_allowed("application/octet-stream"));
        assert_eq!(
            content_type_mime("text/html; charset=utf-8").as_deref(),
            Some("text/html")
        );
        assert_eq!(
            content_type_mime("  Application/JSON "),
            Some("application/json".to_string())
        );
        assert_eq!(content_type_mime(""), None);
        assert_eq!(content_type_mime("; charset=utf-8"), None);
    }

    #[test]
    fn char_cap_truncates_and_notes() {
        let long = "a".repeat(30_000);
        let (content, truncated) = cap_content(&long, false);
        assert!(truncated);
        assert!(content.contains("truncated"));
        assert_eq!(
            content.chars().take_while(|c| *c == 'a').count(),
            FETCH_MAX_CHARS
        );

        let (content, truncated) = cap_content("你好", false);
        assert!(!truncated);
        assert_eq!(content, "你好");

        // A byte-level cap always notes, even if the kept text is short.
        let (content, truncated) = cap_content("hi", true);
        assert!(truncated);
        assert!(content.contains("truncated"));
    }

    #[test]
    fn query_is_capped_at_the_gateway_limit() {
        // The cap counts characters, not bytes: a CJK query must not be cut
        // mid-character and 450 CJK chars cap to 400 chars (1200 bytes).
        assert_eq!(cap_query("x".repeat(500)).chars().count(), 400);
        // Exactly at the cap: unchanged.
        assert_eq!(cap_query("x".repeat(400)).chars().count(), 400);
        // One over the cap: cut back to exactly 400, prefix intact.
        let capped = cap_query(format!("{}tail", "x".repeat(400)));
        assert_eq!(capped.chars().count(), 400);
        assert!(capped.starts_with(&"x".repeat(400)));
        assert!(!capped.contains("tail"));
        // CJK: 450 multibyte characters → 400 characters, none of them torn.
        let cjk = "検".repeat(450);
        let capped = cap_query(cjk);
        assert_eq!(capped.chars().count(), 400);
        assert!(capped.chars().all(|c| c == '検'));
        // Short queries pass through untouched.
        assert_eq!(cap_query("short".to_string()), "short");
        assert_eq!(cap_query("天气 怎么样".to_string()), "天气 怎么样");
    }

    #[test]
    fn http_error_payload_carries_the_status_in_all_languages() {
        let text = fetch_http_error_payload(503).to_string();
        let v: Value = serde_json::from_str(&text).unwrap();
        assert_eq!(v["code"], "fetch_http_error");
        assert!(v["message"]["zh"].as_str().unwrap().contains("503"));
        assert!(v["message"]["en"].as_str().unwrap().contains("503"));
        assert!(v["message"]["ja"].as_str().unwrap().contains("503"));
    }

    #[derive(Debug)]
    struct WrapError(Box<dyn std::error::Error + Send + Sync>);
    impl std::fmt::Display for WrapError {
        fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
            f.write_str("wrap")
        }
    }
    impl std::error::Error for WrapError {
        fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
            Some(self.0.as_ref())
        }
    }

    #[test]
    fn forbidden_redirect_is_found_through_the_source_chain() {
        let wrapped = WrapError(Box::new(ForbiddenRedirect));
        assert!(source_chain_has_forbidden_redirect(&wrapped));
        let plain = WrapError(Box::new(std::io::Error::other("nope")));
        assert!(!source_chain_has_forbidden_redirect(&plain));
    }

    #[tokio::test]
    async fn deadline_decides_and_cancel_stays_a_plain_abort() {
        let err = with_deadline(
            CancellationToken::new(),
            0,
            std::future::pending::<anyhow::Result<()>>(),
            || anyhow::anyhow!("timeout marker"),
        )
        .await
        .unwrap_err();
        assert!(err.to_string().contains("timeout marker"));

        let cancel = CancellationToken::new();
        cancel.cancel();
        let err = with_deadline(
            cancel,
            3600,
            std::future::pending::<anyhow::Result<()>>(),
            || anyhow::anyhow!("timeout marker"),
        )
        .await
        .unwrap_err();
        assert!(err.to_string().contains("aborted"));
    }
}

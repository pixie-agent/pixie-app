//! pixie-app's zero-config model: on first launch the app claims a `gw_` key of
//! its own from the model gateway and keeps it in the app data directory, so the
//! user never has to configure anything. Every later launch reuses that key
//! (API contract: model-gateway `docs/keys-api.md` and `docs/api.md`).
//!
//! - Keys come from the public self-serve endpoint `POST <gateway>/v1/keys` (no
//!   credentials; 200k tokens / 30 days by default, 5 keys per IP per day).
//! - The primary address is tried first. If it is unreachable, times out or
//!   answers 5xx, the fallback address is tried. A 4xx (e.g. the daily per-IP
//!   limit) stops immediately and the gateway's own wording is handed to the UI:
//!   no address switching and no retry loop. Failures cool down (30 s after a
//!   network failure, 10 min after a refusal); a user-initiated click skips it.
//! - The key is only ever sent to the gateway address that issued it. It never
//!   enters the log and never rides along in the status payload. Only an explicit
//!   "copy key" click ([`pixie_gateway_copy_key`]) hands the plaintext to the UI,
//!   so it can be pasted into the gateway portal to log in, check usage or top up.
//! - Priority is decided by `engine::builtin::model_source`:
//!   user configuration > gateway key > not configured.
//! - When the gateway rejects the key as expired / disabled (401) or out of quota
//!   (429 that mentions the quota), `engine::builtin` calls [`renew_if_still`] to
//!   swap in a fresh key silently and retry the request once. If the swap fails
//!   (e.g. the daily allowance is used up) the old key is kept untouched.

use std::fmt;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex as StdMutex, OnceLock};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Emitter};
use tokio::sync::Mutex as AsyncMutex;

use crate::engine::builtin::ModelSource;

/// Gateway primary address (reachable from mainland China).
///
/// Compiled in (release): defaults to the production address, and a build may
/// override it via the `PIXIE_GATEWAY_PRIMARY_URL` compile-time environment
/// variable (recipe for local test builds: `docs/local-gateway-test-build.md`).
/// This is deliberately the only override path — at runtime nothing
/// (environment variables, config files, system properties) can change the
/// address, so a shipped binary always talks to exactly the gateway it was
/// compiled with. With neither variable set, the release addresses below are
/// byte-for-byte the production ones and release behavior is unchanged.
///
/// 缺陷整改（2026-12-28 15:09 误连事件）：debug 构建编译成显式占位地址——
/// 生产地址字符串不得出现在 debug 产物里（出包 grep 规则：debug 包零命中），
/// 正常路径也到不了这里（[`issue_locked`] 的 debug 守卫先拒绝）。
#[cfg(not(debug_assertions))]
pub const PRIMARY_URL: &str = gateway_url(
    option_env!("PIXIE_GATEWAY_PRIMARY_URL"),
    "https://gateway.1forgen.site",
);
#[cfg(debug_assertions)]
pub const PRIMARY_URL: &str = "debug-gateway-disabled.invalid";
/// Gateway fallback address (same database as the primary; only tried when the
/// primary is unreachable or answers 5xx). Same compile-time-only override as
/// [`PRIMARY_URL`], via `PIXIE_GATEWAY_FALLBACK_URL`; same debug placeholder.
#[cfg(not(debug_assertions))]
pub const FALLBACK_URL: &str = gateway_url(
    option_env!("PIXIE_GATEWAY_FALLBACK_URL"),
    "https://model-gateway.needle.workers.dev",
);
#[cfg(debug_assertions)]
pub const FALLBACK_URL: &str = "debug-gateway-disabled.invalid";

/// Resolution shared by the two gateway constants so both branches stay unit
/// tested. `option_env!` is frozen when this crate is compiled and therefore
/// cannot be exercised at runtime — the override branch is tested through this
/// helper instead, and the set-variable end-to-end case is verified on the
/// built artifact (see `docs/local-gateway-test-build.md`).
///
/// 并集解注：debug 构建的常量不经过本函数（占位符直写），此处 `allow` 只压
/// debug 档的 dead_code；release 档它是两个常量的实际实现。
#[allow(dead_code)]
const fn gateway_url<'a>(override_url: Option<&'a str>, production_url: &'a str) -> &'a str {
    match override_url {
        Some(url) => url,
        None => production_url,
    }
}
/// Default model alias on the gateway: the automatic tier (the gateway falls back
/// by availability and rate limits).
pub const DEFAULT_MODEL: &str = "standard";
/// Path of the gateway self-serve portal (also the login entry point).
pub const PORTAL_PATH: &str = "/portal";
/// Tauri event fired whenever the stored key or the last failure changes, e.g.
/// after a silent renewal. Payload: [`GatewayStatus`] (never the plaintext key).
pub const CHANGED_EVENT: &str = "pixie-gateway-changed";

const FILE_NAME: &str = "pixie_gateway.json";
/// Per-address timeout for one key request.
const ISSUE_TIMEOUT: Duration = Duration::from_secs(8);
/// Timeout for the quota query.
const QUOTA_TIMEOUT: Duration = Duration::from_secs(6);
/// Cool-down after an automatic key request failed (the gateway docs ask clients
/// not to retry without bound).
const RETRY_AFTER_NETWORK: Duration = Duration::from_secs(30);
const RETRY_AFTER_REFUSED: Duration = Duration::from_secs(10 * 60);

const USER_AGENT: &str = concat!(
    "Pixie/",
    env!("CARGO_PKG_VERSION"),
    " (+https://github.com/pixie-agent/pixie-app)"
);

/// Why a key request (or quota query) failed. Stable machine-readable values so
/// the UI can word them in every language; the gateway's own wording for a
/// refusal is carried separately in `message`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum GatewayErrorCode {
    /// No gateway address could be connected to.
    Unreachable,
    /// A gateway address accepted the connection but did not answer in time.
    Timeout,
    /// Every gateway address answered with a 5xx.
    ServerError,
    /// The gateway refused the request (4xx, e.g. the daily per-IP limit).
    Refused,
    /// A 2xx reply that did not contain a usable key / quota.
    BadReply,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct GatewayFailure {
    pub code: GatewayErrorCode,
    /// Human-readable line for logs and as a UI fallback. For a refusal this is
    /// the gateway's own message, passed through verbatim.
    pub message: String,
}

impl GatewayFailure {
    fn new(code: GatewayErrorCode, message: impl Into<String>) -> Self {
        Self {
            code,
            message: message.into(),
        }
    }

    fn unreachable() -> Self {
        Self::new(
            GatewayErrorCode::Unreachable,
            "Cannot reach the model gateway",
        )
    }

    fn timeout() -> Self {
        Self::new(
            GatewayErrorCode::Timeout,
            "The model gateway did not answer in time",
        )
    }
}

impl fmt::Display for GatewayFailure {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

/// The gateway key config kept in `<app_data_dir>/pixie_gateway.json` and in memory.
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct StoredGatewayConfig {
    /// The gateway base URL that issued this key (no trailing `/`)
    pub url: String,
    /// `gw_…`. Must never enter the log or a default status output.
    pub key: String,
    pub model: String,
    /// ISO 8601 (UTC)
    #[serde(default)]
    pub expires_at: Option<String>,
    /// Total token allowance; `None` when unlimited or not reported by the gateway.
    #[serde(default)]
    pub quota_tokens: Option<u64>,
    /// Note the gateway stores for this key (`pixie-app-xxxxxxxx`, reused when
    /// the same device swaps keys).
    #[serde(default)]
    pub name: String,
}

impl fmt::Debug for StoredGatewayConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("StoredGatewayConfig")
            .field("url", &self.url)
            .field("key", &mask_key(&self.key))
            .field("model", &self.model)
            .field("expires_at", &self.expires_at)
            .field("quota_tokens", &self.quota_tokens)
            .field("name", &self.name)
            .finish()
    }
}

/// Key mask, same shape as the gateway portal: first 10 characters + `...****`.
pub fn mask_key(key: &str) -> String {
    let chars: Vec<char> = key.trim().chars().collect();
    if chars.len() <= 12 {
        return "****".to_string();
    }
    let head: String = chars[..10].iter().collect();
    format!("{head}...****")
}

/// Gateway state handed to the UI. Never contains the plaintext key.
#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GatewayStatus {
    /// Where the model actually in use comes from: "custom" | "gateway" | "none".
    pub active_source: &'static str,
    /// Whether this device holds a gateway key.
    pub has_key: bool,
    pub url: Option<String>,
    pub model: Option<String>,
    pub key_mask: Option<String>,
    pub expires_at: Option<String>,
    pub quota_tokens: Option<u64>,
    pub portal_url: String,
    /// The last key request failure, if any (`None` after a success).
    pub error: Option<String>,
    /// Machine-readable reason for `error`.
    #[serde(default)]
    pub error_code: Option<GatewayErrorCode>,
}

/// Live quota snapshot (`GET /v1/me`; not behind the quota gate, so it also works
/// once the quota is used up).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GatewayQuota {
    #[serde(default)]
    pub key_mask: Option<String>,
    /// `None` means unlimited.
    #[serde(default)]
    pub quota_tokens: Option<u64>,
    #[serde(default)]
    pub used: u64,
    #[serde(default)]
    pub remaining: Option<u64>,
    #[serde(default)]
    pub expires_at: Option<String>,
    #[serde(default)]
    pub disabled: bool,
    #[serde(default)]
    pub expired: bool,
    #[serde(default)]
    pub sales_enabled: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct GatewayQuotaReply {
    pub ok: bool,
    pub quota: Option<GatewayQuota>,
    pub error: Option<String>,
    /// Machine-readable reason for `error`.
    #[serde(default)]
    pub error_code: Option<GatewayErrorCode>,
}

// ---------------------------------------------------------------------------
// In-process state
// ---------------------------------------------------------------------------

struct Memory {
    config: Option<StoredGatewayConfig>,
    last_name: Option<String>,
    failure: Option<GatewayFailure>,
    retry_at: Option<Instant>,
    dir: Option<PathBuf>,
    #[cfg(test)]
    bases_override: Option<Vec<String>>,
    #[cfg(test)]
    issue_timeout_override: Option<Duration>,
}

fn memory() -> &'static StdMutex<Memory> {
    static MEMORY: OnceLock<StdMutex<Memory>> = OnceLock::new();
    MEMORY.get_or_init(|| {
        StdMutex::new(Memory {
            config: None,
            last_name: None,
            failure: None,
            retry_at: None,
            dir: None,
            #[cfg(test)]
            bases_override: None,
            #[cfg(test)]
            issue_timeout_override: None,
        })
    })
}

fn lock() -> std::sync::MutexGuard<'static, Memory> {
    memory()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Single-flight lock: only one key request goes out to the gateway at a time.
fn issue_lock() -> &'static AsyncMutex<()> {
    static LOCK: OnceLock<AsyncMutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| AsyncMutex::new(()))
}

/// The running app, used to tell the UI about silent renewals. `None` in tests.
fn app_handle() -> &'static OnceLock<AppHandle> {
    static APP: OnceLock<AppHandle> = OnceLock::new();
    &APP
}

/// Called once from `.setup()`: remember the app so key changes can be announced.
pub fn register(app: AppHandle) {
    let _ = app_handle().set(app);
}

fn announce_changed() {
    if let Some(app) = app_handle().get() {
        let _ = app.emit(CHANGED_EVENT, build_status());
    }
}

fn client() -> &'static reqwest::Client {
    static CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .user_agent(USER_AGENT)
            .build()
            .unwrap_or_else(|_| reqwest::Client::new())
    })
}

/// The gateway config currently held in memory.
pub fn current() -> Option<StoredGatewayConfig> {
    lock().config.clone()
}

/// Whether this device holds a gateway key.
pub fn is_present() -> bool {
    lock().config.is_some()
}

#[cfg(test)]
pub(crate) fn set_current(config: Option<StoredGatewayConfig>) {
    let mut mem = lock();
    mem.last_name = config
        .as_ref()
        .map(|c| c.name.clone())
        .filter(|n| !n.is_empty());
    mem.config = config;
    mem.failure = None;
    mem.retry_at = None;
    mem.bases_override = None;
    mem.issue_timeout_override = None;
}

/// Tests only: replace the in-process gateway state.
#[cfg(test)]
pub(crate) fn reset_for_test(
    config: Option<StoredGatewayConfig>,
    dir: Option<PathBuf>,
    bases_override: Option<Vec<String>>,
) {
    let mut mem = lock();
    mem.last_name = config
        .as_ref()
        .map(|c| c.name.clone())
        .filter(|n| !n.is_empty());
    mem.config = config;
    mem.failure = None;
    mem.retry_at = None;
    mem.dir = dir;
    mem.bases_override = bases_override;
    mem.issue_timeout_override = None;
}

/// Tests only: shrink the per-address key request timeout.
#[cfg(test)]
pub(crate) fn set_issue_timeout_for_test(timeout: Duration) {
    lock().issue_timeout_override = Some(timeout);
}

fn active_source_label() -> &'static str {
    match crate::engine::builtin::model_source() {
        ModelSource::User => "custom",
        ModelSource::Gateway => "gateway",
        ModelSource::Missing => "none",
    }
}

fn portal_url_for(config: Option<&StoredGatewayConfig>) -> String {
    let base = config
        .map(|cfg| cfg.url.trim_end_matches('/'))
        .unwrap_or(PRIMARY_URL);
    format!("{base}{PORTAL_PATH}")
}

pub(crate) fn build_status() -> GatewayStatus {
    let active_source = active_source_label();
    let mem = lock();
    let cfg = mem.config.as_ref();
    GatewayStatus {
        active_source,
        has_key: cfg.is_some(),
        url: cfg.map(|c| c.url.clone()),
        model: cfg.map(|c| c.model.clone()),
        key_mask: cfg.map(|c| mask_key(&c.key)),
        expires_at: cfg.and_then(|c| c.expires_at.clone()),
        quota_tokens: cfg.and_then(|c| c.quota_tokens),
        portal_url: portal_url_for(cfg),
        error: mem.failure.as_ref().map(|f| f.message.clone()),
        error_code: mem.failure.as_ref().map(|f| f.code),
    }
}

/// Whether the gateway's error means the key in use can no longer work (expired /
/// disabled / out of quota), which makes a silent swap worthwhile.
/// - 401: the gateway only answers 401 for "Invalid or disabled API key" and
///   「这把钥匙过期了」;
/// - 429: only when the wording explicitly mentions the quota (「额度」/"quota"),
///   so upstream rate limiting is not mistaken for an exhausted key.
pub fn should_renew(status: Option<u16>, detail: Option<&str>) -> bool {
    match status {
        Some(401) => true,
        Some(429) => {
            let text = detail.unwrap_or("");
            text.contains("额度") || text.to_ascii_lowercase().contains("quota")
        }
        _ => false,
    }
}

// ---------------------------------------------------------------------------
// Disk
// ---------------------------------------------------------------------------

fn file_in(dir: &Path) -> PathBuf {
    dir.join(FILE_NAME)
}

fn is_valid(cfg: &StoredGatewayConfig) -> bool {
    !cfg.key.trim().is_empty() && !cfg.url.trim().is_empty() && !cfg.model.trim().is_empty()
}

pub fn load_from_dir(dir: &Path) -> Option<StoredGatewayConfig> {
    let raw = fs::read_to_string(file_in(dir)).ok()?;
    let cfg: StoredGatewayConfig = serde_json::from_str(&raw).ok()?;
    is_valid(&cfg).then_some(cfg)
}

/// The key file is a credential: owner-only permissions where the platform has them.
fn restrict_permissions(path: &Path) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if let Ok(meta) = fs::metadata(path) {
            let mut perms = meta.permissions();
            perms.set_mode(0o600);
            let _ = fs::set_permissions(path, perms);
        }
    }
    #[cfg(not(unix))]
    let _ = path;
}

pub(crate) fn save_to_dir(dir: &Path, cfg: &StoredGatewayConfig) -> Result<(), String> {
    fs::create_dir_all(dir).map_err(|e| format!("Failed to create {}: {e}", dir.display()))?;
    let json = serde_json::to_string_pretty(cfg).map_err(|e| e.to_string())?;
    let path = file_in(dir);
    crate::atomic_write(&path, &json)?;
    restrict_permissions(&path);
    Ok(())
}

/// Called once from `.setup()`: remember the data directory and read the key
/// saved last time into memory. No network access.
pub fn preload_from_dir(dir: &Path) {
    let saved = load_from_dir(dir);
    if let Some(cfg) = &saved {
        log::info!(
            "[gateway] loaded saved key {} ({}, model={})",
            mask_key(&cfg.key),
            cfg.url,
            cfg.model
        );
    }
    let mut mem = lock();
    mem.dir = Some(dir.to_path_buf());
    if mem.config.is_none() {
        if let Some(cfg) = saved {
            if !cfg.name.is_empty() {
                mem.last_name = Some(cfg.name.clone());
            }
            mem.config = Some(cfg);
        }
    }
}

fn ensure_dir(app: &AppHandle) -> Option<PathBuf> {
    if let Some(dir) = lock().dir.clone() {
        return Some(dir);
    }
    match crate::get_data_dir(app) {
        Ok(dir) => {
            lock().dir = Some(dir.clone());
            Some(dir)
        }
        Err(e) => {
            log::warn!("[gateway] cannot resolve app data dir: {e}");
            None
        }
    }
}

/// Remember `cfg` as the key in use (clearing any earlier failure), persist it,
/// and tell the UI.
fn store_config(cfg: StoredGatewayConfig, dir: Option<&Path>) {
    let target_dir = {
        let mut mem = lock();
        if !cfg.name.is_empty() {
            mem.last_name = Some(cfg.name.clone());
        }
        mem.config = Some(cfg.clone());
        mem.failure = None;
        mem.retry_at = None;
        dir.map(Path::to_path_buf).or_else(|| mem.dir.clone())
    };

    if let Some(dir) = target_dir {
        if let Err(e) = save_to_dir(&dir, &cfg) {
            log::warn!("[gateway] failed to persist key (will still use in memory): {e}");
        }
    }
    announce_changed();
}

/// Remember a failed key request and start the cool-down. Returns the failure.
fn store_failure(failure: GatewayFailure, retry_after: Duration) -> GatewayFailure {
    log::info!(
        "[gateway] key request failed ({:?}): {}",
        failure.code,
        failure.message
    );
    lock().failure = Some(failure.clone());
    lock().retry_at = Some(Instant::now() + retry_after);
    announce_changed();
    failure
}

fn active_bases() -> Vec<String> {
    #[cfg(test)]
    if let Some(override_bases) = lock().bases_override.clone() {
        return override_bases;
    }
    vec![PRIMARY_URL.to_string(), FALLBACK_URL.to_string()]
}

fn issue_timeout() -> Duration {
    #[cfg(test)]
    if let Some(timeout) = lock().issue_timeout_override {
        return timeout;
    }
    ISSUE_TIMEOUT
}

// ---------------------------------------------------------------------------
// Talking to the gateway
// ---------------------------------------------------------------------------

#[derive(Deserialize)]
struct IssuedReply {
    #[serde(default)]
    url: Option<String>,
    #[serde(default)]
    key: Option<String>,
    #[serde(default)]
    model: Option<String>,
    #[serde(default)]
    expires_at: Option<String>,
    #[serde(default)]
    quota_tokens: Option<u64>,
}

#[derive(Deserialize)]
struct ErrorEnvelope {
    #[serde(default)]
    error: Option<ErrorDetail>,
    #[serde(default)]
    message: Option<String>,
}

#[derive(Deserialize)]
struct ErrorDetail {
    #[serde(default)]
    message: Option<String>,
}

/// The sentence a human should read from an error reply: the gateway's own
/// message when there is one, otherwise a line naming the status code.
fn parse_error_message(body: &str, status: u16) -> String {
    let extracted = serde_json::from_str::<ErrorEnvelope>(body)
        .ok()
        .and_then(|env| env.error.and_then(|d| d.message).or(env.message))
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    extracted.unwrap_or_else(|| format!("The model gateway answered with status {status}"))
}

enum IssueOutcome {
    Issued(StoredGatewayConfig),
    /// 4xx or a malformed reply: do not try the next address; record the reason
    /// and start the longer cool-down.
    Refused(GatewayFailure),
    /// Unreachable, timed out or 5xx: the next address may be tried.
    Transient(GatewayFailure),
}

async fn issue_on(base: &str, name: &str) -> IssueOutcome {
    let base = base.trim().trim_end_matches('/');
    let sent = client()
        .post(format!("{base}/v1/keys"))
        .json(&serde_json::json!({ "name": name }))
        .timeout(issue_timeout())
        .send()
        .await;
    let response = match sent {
        Ok(resp) => resp,
        Err(e) => {
            let timed_out = e.is_timeout();
            log::warn!("[gateway] unreachable {base}: {}", e.without_url());
            let failure = if timed_out {
                GatewayFailure::timeout()
            } else {
                GatewayFailure::unreachable()
            };
            return IssueOutcome::Transient(failure);
        }
    };
    let status = response.status();
    let body = response.text().await.unwrap_or_default();
    if !status.is_success() {
        let message = parse_error_message(&body, status.as_u16());
        log::warn!("[gateway] {base} returned {status}: {message}");
        return if status.is_server_error() {
            IssueOutcome::Transient(GatewayFailure::new(GatewayErrorCode::ServerError, message))
        } else {
            IssueOutcome::Refused(GatewayFailure::new(GatewayErrorCode::Refused, message))
        };
    }
    let Ok(parsed) = serde_json::from_str::<IssuedReply>(&body) else {
        return IssueOutcome::Refused(GatewayFailure::new(
            GatewayErrorCode::BadReply,
            "The model gateway sent an unexpected reply",
        ));
    };
    let Some(key) = parsed
        .key
        .map(|k| k.trim().to_string())
        .filter(|k| !k.is_empty())
    else {
        return IssueOutcome::Refused(GatewayFailure::new(
            GatewayErrorCode::BadReply,
            "The model gateway did not return a key",
        ));
    };
    IssueOutcome::Issued(StoredGatewayConfig {
        url: parsed
            .url
            .map(|u| u.trim().trim_end_matches('/').to_string())
            .filter(|u| !u.is_empty())
            .unwrap_or_else(|| base.to_string()),
        key,
        model: parsed
            .model
            .map(|m| m.trim().to_string())
            .filter(|m| !m.is_empty())
            .unwrap_or_else(|| DEFAULT_MODEL.to_string()),
        expires_at: parsed.expires_at,
        quota_tokens: parsed.quota_tokens,
        name: name.to_string(),
    })
}

async fn provision_from(bases: &[String], name: &str) -> IssueOutcome {
    let mut last_transient = GatewayFailure::unreachable();
    for base in bases {
        match issue_on(base, name).await {
            IssueOutcome::Issued(cfg) => return IssueOutcome::Issued(cfg),
            IssueOutcome::Refused(failure) => return IssueOutcome::Refused(failure),
            IssueOutcome::Transient(failure) => last_transient = failure,
        }
    }
    IssueOutcome::Transient(last_transient)
}

fn device_client_name() -> String {
    let mut mem = lock();
    if let Some(name) = mem
        .config
        .as_ref()
        .map(|c| c.name.as_str())
        .filter(|n| !n.is_empty())
        .or(mem.last_name.as_deref())
    {
        return name.to_string();
    }
    let fresh = format!(
        "pixie-app-{}",
        &uuid::Uuid::new_v4().simple().to_string()[..8]
    );
    mem.last_name = Some(fresh.clone());
    fresh
}

/// Whether [`issue_locked`] would have to contact the gateway: only when there is
/// no key yet, and (unless the user asked for it) only when the model is not
/// supplied by the user's own configuration — claiming a key nobody would use
/// only burns the daily per-IP allowance.
fn needs_issue(force: bool, source: ModelSource, has_key: bool) -> bool {
    !has_key && (force || source != ModelSource::User)
}

/// 缺陷整改（2026-12-28 15:09 debug 包误领生产网关钥匙）：debug 构建里，来源
/// 解析到「内置网关且无任何显式测试配置」（`ModelSource::Gateway`/`Missing`）
/// 时不发任何网络请求，直接返回下面这条可见错误——它经 `build_status().error`
/// 进前端 `modelNotConfigured()` 的 withReason 展示。显式测试配置
/// （`ModelSource::User`，BASE_URL 指向本机 mock）不受影响，照常使用。
///
/// release 构建无此函数（cfg 编译剔除），行为一字不动。
#[cfg(debug_assertions)]
fn debug_gateway_block() -> Option<GatewayFailure> {
    match crate::engine::builtin::model_source() {
        ModelSource::User => None,
        ModelSource::Gateway | ModelSource::Missing => Some(GatewayFailure::new(
            GatewayErrorCode::Refused,
            "调试包不可用内置网关：在应用数据目录预置 config.json 的 engine_model_configs.builtin（BASE_URL 指向本机测试服务）",
        )),
    }
}

/// Claim a key while already holding `issue_lock()`.
/// - `replace_existing == false`: reuse a key that is already in memory or on
///   disk; while cooling down, a non-`force` call returns the earlier failure.
/// - `replace_existing == true`: always claim a fresh key; on success it replaces
///   memory and disk, on failure the previous key is left untouched.
async fn issue_locked(
    dir: Option<&Path>,
    bases: &[String],
    force: bool,
    replace_existing: bool,
) -> Result<StoredGatewayConfig, GatewayFailure> {
    if !replace_existing {
        if let Some(existing) = current() {
            return Ok(existing);
        }
        if let Some(d) = dir {
            if let Some(saved) = load_from_dir(d) {
                store_config(saved.clone(), None);
                return Ok(saved);
            }
        }
        if !force {
            let mem = lock();
            if mem.retry_at.is_some_and(|at| at > Instant::now()) {
                let failure = mem
                    .failure
                    .clone()
                    .unwrap_or_else(GatewayFailure::unreachable);
                drop(mem);
                return Err(failure);
            }
        }
    }

    // 缺陷整改：debug 构建无显式测试配置时，领钥匙/换钥匙/续钥匙一律在此
    // 拒绝（不发请求）。这是所有会联系网关的路径的唯一咽喉。
    #[cfg(debug_assertions)]
    if let Some(failure) = debug_gateway_block() {
        return Err(store_failure(failure, RETRY_AFTER_REFUSED));
    }

    let name = device_client_name();
    match provision_from(bases, &name).await {
        IssueOutcome::Issued(cfg) => {
            log::info!(
                "[gateway] provisioned key {} ({}, model={}, name={})",
                mask_key(&cfg.key),
                cfg.url,
                cfg.model,
                cfg.name
            );
            store_config(cfg.clone(), dir);
            Ok(cfg)
        }
        IssueOutcome::Refused(failure) => Err(store_failure(failure, RETRY_AFTER_REFUSED)),
        IssueOutcome::Transient(failure) => Err(store_failure(failure, RETRY_AFTER_NETWORK)),
    }
}

/// Make sure this device holds a gateway key: `Some(key)` when it does now,
/// `None` when it still does not (the reason is in [`build_status`]). Never
/// contacts the gateway when a key is already held, or while the user supplies
/// their own model configuration (unless `force` is set).
pub(crate) async fn ensure_key(app: &AppHandle, force: bool) -> Option<StoredGatewayConfig> {
    if !needs_issue(force, crate::engine::builtin::model_source(), is_present()) {
        return current();
    }
    let dir = ensure_dir(app);
    let bases = active_bases();
    let _guard = issue_lock().lock().await;
    issue_locked(dir.as_deref(), &bases, force, false)
        .await
        .ok()
}

/// Called by `engine::builtin` when the gateway rejected the key in use
/// (expired / disabled / out of quota): if memory still holds that same
/// `stale_key` (so concurrent requests do not each claim a new one), claim a
/// fresh key and persist it. If the claim fails, the previous key is left alone.
pub async fn renew_if_still(stale_key: &str) -> Result<StoredGatewayConfig, GatewayFailure> {
    let dir = lock().dir.clone();
    let bases = active_bases();
    renew_from_if_still(stale_key, dir.as_deref(), &bases).await
}

async fn renew_from_if_still(
    stale_key: &str,
    dir: Option<&Path>,
    bases: &[String],
) -> Result<StoredGatewayConfig, GatewayFailure> {
    let _guard = issue_lock().lock().await;
    if let Some(now) = current() {
        if now.key != stale_key {
            // A concurrent request already swapped in a fresh key: reuse it.
            return Ok(now);
        }
    }
    issue_locked(dir, bases, true, true).await
}

// ---------------------------------------------------------------------------
// Quota
// ---------------------------------------------------------------------------

#[derive(Deserialize)]
struct RawMe {
    #[serde(default)]
    key_mask: Option<String>,
    #[serde(default)]
    quota_tokens: Option<u64>,
    #[serde(default)]
    used: u64,
    #[serde(default)]
    remaining: Option<u64>,
    #[serde(default)]
    expires_at: Option<String>,
    #[serde(default)]
    disabled: bool,
    #[serde(default)]
    expired: bool,
    #[serde(default)]
    sales_enabled: bool,
}

async fn fetch_quota_from(base: &str, api_key: &str) -> Result<GatewayQuota, GatewayFailure> {
    let sent = client()
        .get(format!("{}/v1/me", base.trim_end_matches('/')))
        .header("x-api-key", api_key)
        .timeout(QUOTA_TIMEOUT)
        .send()
        .await;
    let response = sent.map_err(|e| {
        let timed_out = e.is_timeout();
        log::warn!("[gateway] quota request failed: {}", e.without_url());
        if timed_out {
            GatewayFailure::timeout()
        } else {
            GatewayFailure::unreachable()
        }
    })?;
    let status = response.status();
    let body = response.text().await.unwrap_or_default();
    if !status.is_success() {
        let message = parse_error_message(&body, status.as_u16());
        let code = if status.is_server_error() {
            GatewayErrorCode::ServerError
        } else {
            GatewayErrorCode::Refused
        };
        return Err(GatewayFailure::new(code, message));
    }
    let raw: RawMe = serde_json::from_str(&body).map_err(|_| {
        GatewayFailure::new(
            GatewayErrorCode::BadReply,
            "The model gateway sent an unexpected quota reply",
        )
    })?;
    Ok(GatewayQuota {
        key_mask: raw.key_mask,
        quota_tokens: raw.quota_tokens,
        used: raw.used,
        remaining: raw.remaining,
        expires_at: raw.expires_at,
        disabled: raw.disabled,
        expired: raw.expired,
        sales_enabled: raw.sales_enabled,
    })
}

fn quota_failure_reply(failure: GatewayFailure) -> GatewayQuotaReply {
    GatewayQuotaReply {
        ok: false,
        quota: None,
        error: Some(failure.message.clone()),
        error_code: Some(failure.code),
    }
}

// ---------------------------------------------------------------------------
// Tauri commands
// ---------------------------------------------------------------------------

/// First launch, or back online: make sure this device holds a gateway key (an
/// existing key is returned without any network access). Skipped while the user
/// supplies their own model configuration, unless `force` is set.
#[tauri::command]
pub async fn pixie_gateway_ensure(app: AppHandle, force: Option<bool>) -> GatewayStatus {
    ensure_key(&app, force.unwrap_or(false)).await;
    build_status()
}

/// The user clicked "get a new key": always claim a fresh one. On success it
/// replaces the previous key; on failure the previous key is kept and the reason
/// is handed to the UI.
#[tauri::command]
pub async fn pixie_gateway_reissue(app: AppHandle) -> GatewayStatus {
    let dir = ensure_dir(&app);
    let bases = active_bases();
    let _guard = issue_lock().lock().await;
    issue_locked(dir.as_deref(), &bases, true, true).await.ok();
    build_status()
}

/// Read this device's gateway state. No network access.
#[tauri::command]
pub fn pixie_gateway_status(app: AppHandle) -> GatewayStatus {
    if current().is_none() {
        if let Some(dir) = ensure_dir(&app) {
            if let Some(saved) = load_from_dir(&dir) {
                store_config(saved, None);
            }
        }
    }
    build_status()
}

/// Fetch the live quota of the current key (`GET /v1/me`) and sync the latest
/// total / expiry into the stored config (e.g. after a top-up in the portal).
#[tauri::command]
pub async fn pixie_gateway_quota(app: AppHandle) -> GatewayQuotaReply {
    let dir = ensure_dir(&app);
    let Some(cfg) = current() else {
        return quota_failure_reply(GatewayFailure::new(
            GatewayErrorCode::Refused,
            "No gateway key has been claimed yet",
        ));
    };
    match fetch_quota_from(&cfg.url, &cfg.key).await {
        Ok(quota) => {
            if cfg.quota_tokens != quota.quota_tokens || cfg.expires_at != quota.expires_at {
                let mut updated = cfg;
                updated.quota_tokens = quota.quota_tokens;
                updated.expires_at = quota.expires_at.clone();
                store_config(updated, dir.as_deref());
            }
            GatewayQuotaReply {
                ok: true,
                quota: Some(quota),
                error: None,
                error_code: None,
            }
        }
        Err(failure) => quota_failure_reply(failure),
    }
}

/// Only when the user explicitly clicks "copy key (log in at the portal)" does
/// this return the plaintext `gw_` key.
#[tauri::command]
pub fn pixie_gateway_copy_key(app: AppHandle) -> Result<String, String> {
    let dir = ensure_dir(&app);
    let cfg = current().or_else(|| dir.as_deref().and_then(load_from_dir));
    cfg.map(|c| c.key)
        .ok_or_else(|| "No gateway key has been claimed yet".to_string())
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use super::test_support::{dead_base, mock_gateway_once, silent_base, temp_dir};
    use super::*;

    fn sample_cfg() -> StoredGatewayConfig {
        StoredGatewayConfig {
            url: PRIMARY_URL.to_string(),
            key: "gw_test_351b6041234567890abcdefghijklmnopqrstuvwxyz".to_string(),
            model: DEFAULT_MODEL.to_string(),
            expires_at: Some("2027-01-12T10:07:29.580Z".to_string()),
            quota_tokens: Some(200_000),
            name: "pixie-app-1a2b3c4d".to_string(),
        }
    }

    struct ClearOnDrop;
    impl Drop for ClearOnDrop {
        fn drop(&mut self) {
            reset_for_test(None, None, None);
        }
    }

    /// Shares the model-config test lock so these tests do not interfere with
    /// `engine::builtin::tests`, which reads the same global state.
    fn fresh_state() -> (std::sync::MutexGuard<'static, ()>, ClearOnDrop) {
        let guard = crate::engine::shared::lock_model_configs_for_tests();
        reset_for_test(None, None, None);
        (guard, ClearOnDrop)
    }

    /// 给引擎写显式测试配置（`ModelSource::User`）：直连 `issue_locked` /
    /// `renew_from_if_still` 的既有单测在 debug 构建里要靠它被
    /// `debug_gateway_block` 守卫放行（release 下该守卫不存在，此配置无影响）。
    /// 调用方持有 [`fresh_state`] 的共享锁。返回的守卫 Drop 时清理——测试
    /// 中途一败也把状态复原，不会把「显式配置」漏给后面跑的测试（与
    /// builtin 测试的 `CleanUp` 同款模式）。绑定名别用 `let _ =`（那会立刻
    /// 丢弃），要 `let _explicit = …` 让它活到测试体末尾。
    fn enable_explicit_test_config() -> ExplicitTestConfig {
        crate::engine::shared::set_engine_model_config(
            "builtin",
            [
                ("ANTHROPIC_API_KEY", "test-custom-key"),
                ("ANTHROPIC_BASE_URL", "http://127.0.0.1:9/unreachable"),
                ("ANTHROPIC_MODEL", "test-custom-model"),
            ]
            .into_iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect(),
        );
        ExplicitTestConfig
    }

    /// [`enable_explicit_test_config`] 返回的清理守卫。
    struct ExplicitTestConfig;
    impl Drop for ExplicitTestConfig {
        fn drop(&mut self) {
            crate::engine::shared::set_engine_model_config("builtin", HashMap::new());
        }
    }

    /// Compiled without `PIXIE_GATEWAY_*` (as CI does), the constants must be
    /// the production addresses verbatim. This doubles as the tripwire for
    /// local test builds: compiling the tests with either variable set turns
    /// this red, so a test build can never be mistaken for a production build.
    /// The override branch of `option_env!` cannot be exercised at runtime (it
    /// is frozen when this crate is compiled), so the resolution logic is
    /// tested through `gateway_url` in the next test, and the set-variable case
    /// is verified end-to-end on the built artifact per
    /// `docs/local-gateway-test-build.md`.
    ///
    /// 并集解（集成 af87c2d）：常量按构建档位拆分（release=dup 的 option_env
    /// 开关版，debug=守卫占位符），所以本断言只在 release 档成立；debug 档由
    /// 下一个测试钉住占位符。
    #[cfg(not(debug_assertions))]
    #[test]
    fn gateway_urls_default_to_production_when_env_unset() {
        assert_eq!(PRIMARY_URL, "https://gateway.1forgen.site");
        assert_eq!(FALLBACK_URL, "https://model-gateway.needle.workers.dev");
    }

    /// debug 档（`cargo test` 默认）的对应不变式：占位符地址，生产串零出现
    /// （出包 grep 规则的源码侧镜像）。
    #[cfg(debug_assertions)]
    #[test]
    fn gateway_urls_are_the_debug_placeholder() {
        assert_eq!(PRIMARY_URL, "debug-gateway-disabled.invalid");
        assert_eq!(FALLBACK_URL, "debug-gateway-disabled.invalid");
    }

    #[test]
    fn gateway_url_resolution_prefers_the_override_when_present() {
        const PROD: &str = "https://gateway.example";
        assert_eq!(gateway_url(None, PROD), PROD);
        assert_eq!(
            gateway_url(Some("https://127.0.0.1:9/"), PROD),
            "https://127.0.0.1:9/"
        );
    }

    /// 分档位无关的绊线（dup 原文）：ci.yml 的 Rust 检查跑调试档，带
    /// #[cfg(not(debug_assertions))] 的生产常量断言在 CI 里一次不跑——本测试
    /// 在任何档位都跑：测试构建里 PIXIE_GATEWAY_* 一旦被设就红，测试构建
    /// 永远不会带着网关覆盖开关被误当生产构建。
    #[test]
    fn gateway_override_env_is_unset_in_test_builds() {
        assert!(
            option_env!("PIXIE_GATEWAY_PRIMARY_URL").is_none(),
            "PIXIE_GATEWAY_PRIMARY_URL is set: test builds must not carry a gateway override"
        );
        assert!(
            option_env!("PIXIE_GATEWAY_FALLBACK_URL").is_none(),
            "PIXIE_GATEWAY_FALLBACK_URL is set: test builds must not carry a gateway override"
        );
    }

    #[test]
    fn mask_debug_and_status_never_leak_the_key() {
        let (_guard, _clear) = fresh_state();
        assert_eq!(mask_key("gw_test_351b6041234567890"), "gw_test_35...****");
        assert_eq!(mask_key("gw_short"), "****");
        assert_eq!(mask_key(""), "****");

        let cfg = sample_cfg();
        let dbg = format!("{cfg:?}");
        assert!(dbg.contains("gw_test_35...****"), "{dbg}");
        assert!(!dbg.contains("abcdefghijklmnopqrstuvwxyz"), "{dbg}");

        reset_for_test(Some(cfg), None, None);
        let json = serde_json::to_string(&build_status()).unwrap();
        assert!(json.contains("\"keyMask\":\"gw_test_35...****\""), "{json}");
        assert!(!json.contains("abcdefghijklmnopqrstuvwxyz"), "{json}");
        // The one `gw_` is the mask; the portal URL carries no key either.
        assert_eq!(json.matches("gw_").count(), 1, "{json}");
        assert!(
            json.contains(&format!("\"portalUrl\":\"{PRIMARY_URL}{PORTAL_PATH}\"")),
            "{json}"
        );
        assert_eq!(json.matches(PRIMARY_URL).count(), 2, "{json}");
    }

    #[test]
    fn preload_and_persistence_roundtrip_and_reject_corrupt_files() {
        let (_guard, _clear) = fresh_state();
        let dir = temp_dir();
        let cfg = sample_cfg();
        save_to_dir(&dir, &cfg).unwrap();
        preload_from_dir(&dir);
        assert_eq!(current(), Some(cfg.clone()));
        // Re-running with nothing in memory reloads it from disk.
        reset_for_test(None, None, None);
        preload_from_dir(&dir);
        assert_eq!(current(), Some(cfg.clone()));
        // The key lives in its own file, not among the app's other settings.
        assert_eq!(
            file_in(&dir).file_name().and_then(|n| n.to_str()),
            Some("pixie_gateway.json")
        );
        let raw = fs::read_to_string(file_in(&dir)).unwrap();
        assert!(raw.contains("abcdefghijklmnopqrstuvwxyz"));
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(file_in(&dir)).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600, "key file must be owner-only");
        }

        for bad in [
            "{not json",
            "{}",
            r#"{"url":"https://x.example","key":"","model":"standard"}"#,
            r#"{"url":"","key":"gw_test_x","model":"standard"}"#,
            r#"{"url":"https://x.example","key":"gw_test_x","model":" "}"#,
        ] {
            fs::write(file_in(&dir), bad).unwrap();
            assert_eq!(load_from_dir(&dir), None);
        }
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn should_renew_matches_expired_disabled_and_quota_exhausted_only() {
        assert!(should_renew(Some(401), Some("Invalid or disabled API key")));
        assert!(should_renew(Some(401), Some("这把钥匙过期了")));
        assert!(should_renew(Some(429), Some("这把钥匙的额度用完了")));
        assert!(should_renew(Some(429), Some("quota exceeded")));
        // Plain rate limiting, an upstream 500 and a 400 do not trigger a swap.
        assert!(!should_renew(
            Some(429),
            Some("rate limit exceeded, try again")
        ));
        assert!(!should_renew(Some(500), Some("额度")));
        assert!(!should_renew(Some(400), Some("bad request")));
        assert!(!should_renew(
            Some(403),
            Some("Invalid or disabled API key")
        ));
        assert!(!should_renew(None, None));
        assert!(!should_renew(Some(429), None));
    }

    #[test]
    fn a_key_is_only_claimed_when_one_is_needed() {
        // Nothing configured, no key: claim on first launch.
        assert!(needs_issue(false, ModelSource::Missing, false));
        assert!(needs_issue(false, ModelSource::Gateway, false));
        // Already holding a key: never contact the gateway.
        assert!(!needs_issue(false, ModelSource::Missing, true));
        assert!(!needs_issue(true, ModelSource::Missing, true));
        // The user supplies their own model: stay out of the daily allowance...
        assert!(!needs_issue(false, ModelSource::User, false));
        // ...unless they explicitly asked for a key.
        assert!(needs_issue(true, ModelSource::User, false));
    }

    #[test]
    fn public_endpoint_provision_and_unreachable_fallback_and_4xx_no_fallback() {
        let (_guard, _clear) = fresh_state();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
        let (base, task, rx) = mock_gateway_once(
            200,
            r#"{"key":"gw_test_public_0123456789","expires_at":"2027-01-12T10:07:29.580Z","quota_tokens":200000}"#,
        )
        .await;
        let IssueOutcome::Issued(cfg) =
            provision_from(std::slice::from_ref(&base), "pixie-app-1a2b3c4d").await
        else {
            panic!("expected key");
        };
        let req = rx.await.unwrap();
        task.await.unwrap();
        // The public self-serve endpoint, with only a display name and no credential.
        assert!(req.starts_with("POST /v1/keys HTTP/1.1"), "{req}");
        assert!(req.contains("\"name\":\"pixie-app-1a2b3c4d\""), "{req}");
        assert!(!req.to_ascii_lowercase().contains("x-api-key"), "{req}");
        assert!(!req.to_ascii_lowercase().contains("authorization"), "{req}");
        // The public endpoint returns no url/model: the issuing address and the default alias are used.
        assert_eq!(cfg.url, base);
        assert_eq!(cfg.model, DEFAULT_MODEL);
        assert_eq!(cfg.quota_tokens, Some(200_000));
        assert_eq!(cfg.expires_at.as_deref(), Some("2027-01-12T10:07:29.580Z"));

        // An unreachable primary falls back to the backup address.
        let dead = dead_base().await;
        let (backup, task2, rx2) = mock_gateway_once(
            200,
            r#"{"url":"https://gateway.example/","key":"gw_test_backup_0123456789","model":"premium ","quota_tokens":200000}"#,
        )
        .await;
        let IssueOutcome::Issued(cfg2) =
            provision_from(&[dead.clone(), backup.clone()], "pixie-app-2").await
        else {
            panic!("expected fallback to succeed");
        };
        rx2.await.unwrap();
        task2.await.unwrap();
        // A url/model in the reply win (trimmed), so the key is used where it was issued.
        assert_eq!(cfg2.url, "https://gateway.example");
        assert_eq!(cfg2.model, "premium");
        assert_eq!(cfg2.key, "gw_test_backup_0123456789");

        // A 429 stops right there: the backup address is never asked.
        let (limited, task3, rx3) = mock_gateway_once(
            429,
            r#"{"type":"error","error":{"type":"rate_limit_error","message":"今天从这个地址发的钥匙够多了"}}"#,
        )
        .await;
        let IssueOutcome::Refused(failure) = provision_from(&[limited, dead], "pixie-app-3").await
        else {
            panic!("expected refusal");
        };
        rx3.await.unwrap();
        task3.await.unwrap();
        assert_eq!(failure.code, GatewayErrorCode::Refused);
        assert_eq!(failure.message, "今天从这个地址发的钥匙够多了");
        });
    }

    #[test]
    fn server_errors_timeouts_and_replies_without_a_key_are_classified() {
        let (_guard, _clear) = fresh_state();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            // 5xx on the primary: transient, so the backup is tried next.
            let (broken, task, rx) = mock_gateway_once(
                503,
                r#"{"type":"error","error":{"type":"api_error","message":"upstream is down"}}"#,
            )
            .await;
            let (backup, task2, rx2) =
                mock_gateway_once(200, r#"{"key":"gw_test_after_503"}"#).await;
            let IssueOutcome::Issued(cfg) =
                provision_from(&[broken.clone(), backup.clone()], "pixie-app-5xx").await
            else {
                panic!("expected the backup to issue after a 5xx");
            };
            rx.await.unwrap();
            rx2.await.unwrap();
            task.await.unwrap();
            task2.await.unwrap();
            assert_eq!(cfg.key, "gw_test_after_503");

            // Only 5xx everywhere: reported as a server error with the gateway's wording.
            let (broken2, task3, _rx3) = mock_gateway_once(502, "Bad gateway").await;
            let IssueOutcome::Transient(failure) =
                provision_from(std::slice::from_ref(&broken2), "pixie-app-502").await
            else {
                panic!("expected a transient failure");
            };
            task3.await.unwrap();
            assert_eq!(failure.code, GatewayErrorCode::ServerError);
            assert_eq!(
                failure.message,
                "The model gateway answered with status 502"
            );

            // Nobody listening: unreachable.
            let dead = dead_base().await;
            let IssueOutcome::Transient(failure) =
                provision_from(std::slice::from_ref(&dead), "pixie-app-dead").await
            else {
                panic!("expected a transient failure");
            };
            assert_eq!(failure.code, GatewayErrorCode::Unreachable);

            // Accepts the connection but never answers: a timeout (shortened for the test).
            set_issue_timeout_for_test(Duration::from_millis(300));
            let silent = silent_base().await;
            let IssueOutcome::Transient(failure) =
                provision_from(std::slice::from_ref(&silent), "pixie-app-slow").await
            else {
                panic!("expected a transient failure");
            };
            assert_eq!(failure.code, GatewayErrorCode::Timeout);

            // 2xx without a usable key: refused, no other address is tried.
            let (empty, task4, rx4) = mock_gateway_once(200, r#"{"ok":true}"#).await;
            let dead = dead_base().await;
            let IssueOutcome::Refused(failure) =
                provision_from(&[empty, dead], "pixie-app-bad").await
            else {
                panic!("expected a refusal");
            };
            rx4.await.unwrap();
            task4.await.unwrap();
            assert_eq!(failure.code, GatewayErrorCode::BadReply);
            set_issue_timeout_for_test(ISSUE_TIMEOUT);
        });
    }

    #[test]
    fn cooldown_blocks_auto_retry_until_forced_and_reissue_keeps_old_key_on_failure() {
        let (_guard, _clear) = fresh_state();
        // debug 构建的 debug_gateway_block 守卫会拒绝无显式测试配置的领钥匙；
        // 本测试走的是直连 issue_locked 的单元路径，须以显式测试配置放行。
        let _explicit = enable_explicit_test_config();
        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(async {
            let dir = temp_dir();
            reset_for_test(None, Some(dir.clone()), None);

            let (limited, task, rx) = mock_gateway_once(
                429,
                r#"{"type":"error","error":{"type":"rate_limit_error","message":"今天从这个地址发的钥匙够多了"}}"#,
            )
            .await;
            let err1 = issue_locked(Some(&dir), &[limited], false, false)
                .await
                .unwrap_err();
            rx.await.unwrap();
            task.await.unwrap();
            assert_eq!(err1.message, "今天从这个地址发的钥匙够多了");
            // The refusal is what the UI sees, with a code it can word itself.
            let status = build_status();
            assert!(!status.has_key);
            assert_eq!(status.error.as_deref(), Some("今天从这个地址发的钥匙够多了"));
            assert_eq!(status.error_code, Some(GatewayErrorCode::Refused));
            assert!(status.key_mask.is_none());

            // While cooling down a non-forced call sends no HTTP at all, even when
            // given a working address.
            let (good, task2, _rx2) = mock_gateway_once(
                200,
                r#"{"key":"gw_test_should_not_be_called_yet","quota_tokens":200000}"#,
            )
            .await;
            let err2 = issue_locked(Some(&dir), std::slice::from_ref(&good), false, false)
                .await
                .unwrap_err();
            assert_eq!(err2.message, "今天从这个地址发的钥匙够多了");

            // A forced retry (the user clicked) skips the cool-down and succeeds.
            let ok = issue_locked(Some(&dir), &[good], true, false).await.unwrap();
            task2.await.unwrap();
            assert_eq!(ok.key, "gw_test_should_not_be_called_yet");
            assert_eq!(
                load_from_dir(&dir).unwrap().key,
                "gw_test_should_not_be_called_yet"
            );
            // The success cleared the earlier failure.
            let status = build_status();
            assert!(status.has_key);
            assert!(status.error.is_none() && status.error_code.is_none());

            // A failed "get a new key" leaves the previous key in memory and on disk.
            let dead = dead_base().await;
            let reissue_err = issue_locked(Some(&dir), &[dead], true, true)
                .await
                .unwrap_err();
            assert_eq!(reissue_err.code, GatewayErrorCode::Unreachable);
            assert_eq!(current().unwrap().key, "gw_test_should_not_be_called_yet");
            assert_eq!(
                load_from_dir(&dir).unwrap().key,
                "gw_test_should_not_be_called_yet"
            );
            // ...and the UI still has the key, next to the reason the swap failed.
            let status = build_status();
            assert!(status.has_key);
            assert_eq!(status.error_code, Some(GatewayErrorCode::Unreachable));

            fs::remove_dir_all(&dir).unwrap();
        });
    }

    #[test]
    fn renew_if_still_replaces_stale_key_once_and_skips_when_already_replaced() {
        let (_guard, _clear) = fresh_state();
        // debug 构建守卫放行： renewal 直连 renew_from_if_still，须显式测试配置。
        let _explicit = enable_explicit_test_config();
        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(async {
            let dir = temp_dir();
            let old = StoredGatewayConfig {
                url: PRIMARY_URL.to_string(),
                key: "gw_test_old_expired_key_0000".to_string(),
                model: DEFAULT_MODEL.to_string(),
                expires_at: None,
                quota_tokens: Some(200_000),
                name: "pixie-app-keepname".to_string(),
            };
            save_to_dir(&dir, &old).unwrap();
            reset_for_test(Some(old.clone()), Some(dir.clone()), None);

            let (base, task, rx) = mock_gateway_once(
                200,
                r#"{"key":"gw_test_brand_new_key_12345","quota_tokens":200000}"#,
            )
            .await;
            let renewed = renew_from_if_still(&old.key, Some(&dir), &[base])
                .await
                .unwrap();
            let req = rx.await.unwrap();
            task.await.unwrap();
            // Swapping keeps the same device note name.
            assert!(req.contains("\"name\":\"pixie-app-keepname\""), "{req}");
            assert_eq!(renewed.key, "gw_test_brand_new_key_12345");
            assert_eq!(
                load_from_dir(&dir).unwrap().key,
                "gw_test_brand_new_key_12345"
            );

            // A concurrent request arriving with the already-stale key reuses the
            // fresh one without sending another request.
            let dead = dead_base().await;
            let reused = renew_from_if_still(&old.key, Some(&dir), std::slice::from_ref(&dead))
                .await
                .unwrap();
            assert_eq!(reused.key, "gw_test_brand_new_key_12345");

            // When the swap fails the stale key stays in place.
            let failure = renew_from_if_still(&renewed.key, Some(&dir), &[dead])
                .await
                .unwrap_err();
            assert_eq!(failure.code, GatewayErrorCode::Unreachable);
            assert_eq!(current().unwrap().key, "gw_test_brand_new_key_12345");
            assert_eq!(
                load_from_dir(&dir).unwrap().key,
                "gw_test_brand_new_key_12345"
            );

            fs::remove_dir_all(&dir).unwrap();
        });
    }

    /// 缺陷整改单测（仅 debug 构建）：无显式测试配置时拒绝内置网关。
    /// base 用不可达地址做判别：守卫生效 → 不发请求、立即返回调试错误；
    /// 守卫若失效 → provision_from 会对不可达地址回 Unreachable，消息断言失败。
    #[test]
    #[cfg(debug_assertions)]
    fn debug_blocks_builtin_gateway_without_explicit_test_config() {
        let (_guard, _clear) = fresh_state();
        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(async {
            let dir = temp_dir();
            reset_for_test(None, Some(dir.clone()), None);
            // fresh_state 未写引擎测试配置 → model_source() = Missing。
            let unreachable = dead_base().await;
            let err = issue_locked(Some(&dir), &[unreachable], true, false)
                .await
                .unwrap_err();
            assert_eq!(
                err.message,
                "调试包不可用内置网关：在应用数据目录预置 config.json 的 engine_model_configs.builtin（BASE_URL 指向本机测试服务）"
            );
            // 失败原因进 build_status（前端 modelNotConfigured withReason 的来源）。
            let status = build_status();
            assert!(!status.has_key);
            assert_eq!(status.error_code, Some(GatewayErrorCode::Refused));
            assert_eq!(
                status.error.as_deref(),
                Some("调试包不可用内置网关：在应用数据目录预置 config.json 的 engine_model_configs.builtin（BASE_URL 指向本机测试服务）")
            );

            fs::remove_dir_all(&dir).unwrap();
        });
    }

    /// 缺陷整改单测（仅 debug 构建）：显式 BASE_URL 测试配置放行——
    /// issue_locked 照常向给定地址领到钥匙。
    #[test]
    #[cfg(debug_assertions)]
    fn debug_allows_explicit_base_url_test_config() {
        let (_guard, _clear) = fresh_state();
        let _explicit = enable_explicit_test_config();
        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(async {
            let dir = temp_dir();
            reset_for_test(None, Some(dir.clone()), None);
            let (base, task, rx) = mock_gateway_once(
                200,
                r#"{"key":"gw_test_debug_allowed_key_01","quota_tokens":200000}"#,
            )
            .await;
            let ok = issue_locked(Some(&dir), &[base], true, false)
                .await
                .unwrap();
            rx.await.unwrap();
            task.await.unwrap();
            assert_eq!(ok.key, "gw_test_debug_allowed_key_01");
            assert!(load_from_dir(&dir).is_some());

            fs::remove_dir_all(&dir).unwrap();
        });
    }

    #[test]
    fn fetch_quota_parses_v1_me_and_surfaces_gateway_errors() {
        let (_guard, _clear) = fresh_state();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
        let (base, task, rx) = mock_gateway_once(
            200,
            r#"{"key_id":"key_x","key_mask":"gw_test_351...****","quota_tokens":200000,"used":15320,"remaining":184680,"expires_at":"2027-01-12T10:07:29.580Z","disabled":false,"expired":false,"sales_enabled":false}"#,
        )
        .await;
        let quota = fetch_quota_from(&base, "gw_test_351b6041234567890abcdefghijklmnopqrstuvwxyz")
            .await
            .unwrap();
        let req = rx.await.unwrap();
        task.await.unwrap();
        assert!(req.starts_with("GET /v1/me HTTP/1.1"), "{req}");
        assert!(
            req.to_ascii_lowercase()
                .contains("x-api-key: gw_test_351b6041234567890abcdefghijklmnopqrstuvwxyz"),
            "{req}"
        );
        assert_eq!(quota.quota_tokens, Some(200_000));
        assert_eq!(quota.used, 15_320);
        assert_eq!(quota.remaining, Some(184_680));
        assert!(!quota.disabled);
        assert!(!quota.expired);
        // The quota reply carries only the mask.
        let json = serde_json::to_string(&quota).unwrap();
        assert!(!json.contains("abcdefghijklmnopqrstuvwxyz"), "{json}");

        let (base2, task2, _rx2) = mock_gateway_once(
            401,
            r#"{"type":"error","error":{"type":"authentication_error","message":"Invalid or disabled API key"}}"#,
        )
        .await;
        let failure = fetch_quota_from(&base2, "gw_test_bad").await.unwrap_err();
        task2.await.unwrap();
        assert_eq!(failure.message, "Invalid or disabled API key");
        assert_eq!(failure.code, GatewayErrorCode::Refused);

        let (base3, task3, _rx3) = mock_gateway_once(200, "not json").await;
        let failure = fetch_quota_from(&base3, "gw_test_bad").await.unwrap_err();
        task3.await.unwrap();
        assert_eq!(failure.code, GatewayErrorCode::BadReply);
        });
    }
}

/// Stand-ins shared with `engine::builtin::tests`, which runs whole turns
/// against a local gateway + model endpoint.
#[cfg(test)]
pub(crate) mod test_support {
    use std::fs;
    use std::path::PathBuf;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    pub(crate) fn temp_dir() -> PathBuf {
        let dir = std::env::temp_dir().join(format!("pixie-gateway-test-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    /// A local stand-in for the gateway: listens on 127.0.0.1, answers exactly one
    /// request with `status` / `body`, and hands the raw request back.
    pub(crate) async fn mock_gateway_once(
        status: u16,
        body: &str,
    ) -> (
        String,
        tokio::task::JoinHandle<()>,
        tokio::sync::oneshot::Receiver<String>,
    ) {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let (tx, rx) = tokio::sync::oneshot::channel();
        let body = body.to_string();
        let task = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut raw = Vec::new();
            let mut buf = [0u8; 4096];
            let head_end = loop {
                if let Some(at) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                    break at + 4;
                }
                let n = socket.read(&mut buf).await.unwrap();
                assert!(n > 0, "connection closed early");
                raw.extend_from_slice(&buf[..n]);
            };
            let head = String::from_utf8_lossy(&raw[..head_end]).to_string();
            let len: usize = head
                .lines()
                .find_map(|line| {
                    line.to_ascii_lowercase()
                        .strip_prefix("content-length:")
                        .map(|v| v.trim().parse().unwrap())
                })
                .unwrap_or(0);
            while raw.len() < head_end + len {
                let n = socket.read(&mut buf).await.unwrap();
                assert!(n > 0, "body truncated");
                raw.extend_from_slice(&buf[..n]);
            }
            let _ = tx.send(String::from_utf8_lossy(&raw).into_owned());
            let reason = if status == 200 { "OK" } else { "Error" };
            let reply = format!(
            "HTTP/1.1 {status} {reason}\r\ncontent-type: application/json\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
            body.len()
        );
            let _ = socket.write_all(reply.as_bytes()).await;
        });
        (base, task, rx)
    }

    /// A port nobody listens on.
    pub(crate) async fn dead_base() -> String {
        let addr = tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .unwrap()
            .local_addr()
            .unwrap();
        format!("http://{addr}")
    }

    /// Accepts connections and never answers (keeps them open).
    pub(crate) async fn silent_base() -> String {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        tokio::spawn(async move {
            let mut held = Vec::new();
            while let Ok((socket, _)) = listener.accept().await {
                held.push(socket);
            }
        });
        base
    }
}

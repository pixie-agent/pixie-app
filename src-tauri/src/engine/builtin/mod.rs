//! Builtin engine — an in-process agent loop powered by the `pixie-pi` library.
//!
//! The other engines (claude, cursor, codebuddy) spawn an external CLI process
//! and parse its NDJSON. The builtin engine instead runs the agent loop directly
//! in Rust, driving [`pixie_pi::AgentSession`] and mapping its [`AgentEvent`]s
//! onto pixie's engine-agnostic [`NormalizedEvent`]s over an mpsc channel.
//!
//! Where the model comes from is decided by [`model_source`]: the user's own
//! configuration (Settings → custom model, or `ANTHROPIC_*` env vars) wins, then
//! the key claimed automatically from the model gateway on first launch
//! (`crate::pixie_gateway`), otherwise nothing is configured.
//!
//! A model request can fail after the turn has started. `pixie-pi` reports that as
//! a terminal error message that carries no text, so this module surfaces it as
//! [`NormalizedEvent::ApiError`] — and, when a gateway key was rejected as
//! expired / out of quota, silently swaps in a fresh key and retries once.

use std::collections::{HashMap, HashSet};
use std::fmt;
use std::path::PathBuf;
use std::sync::Arc;

use anyhow::Result;
use futures_util::StreamExt;
use tokio::sync::Mutex;
use tokio_util::sync::CancellationToken;

use pixie_pi::ai::now_ms;
use pixie_pi::ai::stream::AssistantMessageEvent;
use pixie_pi::ai::types::{
    Api, AssistantMessage, ContentBlock, StopReason, ToolResultContent, ToolResultMessage,
};
use pixie_pi::{AgentEvent, AgentSession, Message, Model, ThinkingLevel, UserMessage};

use super::{EngineStatus, NormalizedEvent, ToolEvent, ToolEventKind, UsageInfo};
use crate::pixie_gateway::{self, mask_key, GatewayFailure};

/// Fallback Anthropic model for the builtin engine when no model is configured.
pub const DEFAULT_MODEL: &str = "claude-sonnet-4-20250514";
/// The Anthropic endpoint used when nothing else is configured.
const DEFAULT_BASE_URL: &str = "https://api.anthropic.com";
/// How `pixie-pi` words a non-2xx reply: `Anthropic API error (<status>): <body>`.
const API_ERROR_PREFIX: &str = "Anthropic API error (";
/// Stable marker inside the "nothing configured" error, so the UI can word that
/// error in the user's language instead of matching on prose.
pub const NOT_CONFIGURED_MARKER: &str = "builtin_model_not_configured";
/// Longest model-side error text kept for the UI and the log.
const MAX_DETAIL_CHARS: usize = 300;

// ---------------------------------------------------------------------------
// Model source
// ---------------------------------------------------------------------------

/// The three settings fields (also the env var names) that make up a custom
/// model configuration. Filling in any one of them means the whole set is the
/// user's — the gateway key never fills in a gap.
const CONFIG_KEYS: [&str; 3] = ["ANTHROPIC_API_KEY", "ANTHROPIC_BASE_URL", "ANTHROPIC_MODEL"];

/// Where the builtin engine's model configuration comes from.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ModelSource {
    /// The user's own configuration: any of the three settings has a value
    /// (Settings → custom model, or an `ANTHROPIC_*` env var).
    User,
    /// The key claimed automatically from the model gateway on first launch
    /// (see `crate::pixie_gateway`).
    Gateway,
    /// Neither.
    Missing,
}

/// How a session asks the model to think.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct ThinkingMode {
    /// The session's thinking level, sent with every request.
    level: ThinkingLevel,
    /// Ask for Anthropic's adaptive thinking (`thinking: adaptive` +
    /// `output_config.effort`) instead of a token budget.
    force_adaptive: bool,
}

impl ModelSource {
    /// The thinking setting that goes with the source.
    fn thinking(self) -> ThinkingMode {
        match self {
            // The gateway's `standard` tier can land on a model that refuses to
            // run with thinking off (MiniMax-M4: "requires adaptive thinking;
            // thinking.type=disabled is not allowed"), so a gateway session
            // always asks for adaptive thinking — at the low effort, like
            // Roam's default.
            ModelSource::Gateway => ThinkingMode {
                level: ThinkingLevel::Low,
                force_adaptive: true,
            },
            // The user's own endpoint may not know `thinking` or
            // `output_config` at all: thinking stays off, as before.
            ModelSource::User | ModelSource::Missing => ThinkingMode {
                level: ThinkingLevel::Off,
                force_adaptive: false,
            },
        }
    }
}

/// Priority: the user's own configuration > gateway key > not configured.
fn pick_source(has_user_value: impl Fn(&str) -> bool, gateway_present: bool) -> ModelSource {
    if CONFIG_KEYS.iter().any(|key| has_user_value(key)) {
        ModelSource::User
    } else if gateway_present {
        ModelSource::Gateway
    } else {
        ModelSource::Missing
    }
}

/// The user's own value for `key`: Settings → environment variable, trimmed.
/// `None` when unset or blank.
fn user_value(key: &str) -> Option<String> {
    super::shared::get_model_config_value("builtin", key)
        .or_else(|| env_value(key))
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
}

/// A variable of the process environment.
fn env_value(key: &str) -> Option<String> {
    // Tests use a stand-in environment (see `set_test_env`).
    #[cfg(test)]
    if let Some(env) = test_env_cell()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .clone()
    {
        return env.get(key).cloned();
    }
    std::env::var(key).ok()
}

/// Tests only: the stand-in for the process environment, or `None` for the real one.
#[cfg(test)]
type TestEnv = std::collections::HashMap<String, String>;

#[cfg(test)]
fn test_env_cell() -> &'static std::sync::Mutex<Option<TestEnv>> {
    static ENV: std::sync::Mutex<Option<TestEnv>> = std::sync::Mutex::new(None);
    &ENV
}

/// Tests only: replace the environment the engine reads, so the tests neither
/// depend on nor touch a developer's real `ANTHROPIC_*` variables. The stand-in
/// lasts until the next call and must only be set while holding
/// `shared::lock_model_configs_for_tests`.
#[cfg(test)]
pub(crate) fn set_test_env(pairs: &[(&str, &str)]) {
    let env: TestEnv = pairs
        .iter()
        .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
        .collect();
    *test_env_cell()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner()) = Some(env);
}

pub fn model_source() -> ModelSource {
    pick_source(|key| user_value(key).is_some(), pixie_gateway::is_present())
}

/// Everything a builtin session needs to reach a model, resolved in one go so
/// the key, base URL and model always come from the same source.
#[derive(Clone, PartialEq, Eq)]
pub struct ResolvedModel {
    pub source: ModelSource,
    /// Empty when nothing is configured.
    pub api_key: String,
    /// `None` = the default Anthropic endpoint.
    pub base_url: Option<String>,
    /// The engine-level model; a per-conversation override is applied on top.
    pub model: String,
}

// Never print the key, not even in masked form: `Debug` may end up in a log.
impl fmt::Debug for ResolvedModel {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ResolvedModel")
            .field("source", &self.source)
            .field("has_api_key", &!self.api_key.is_empty())
            .field("base_url", &self.base_url)
            .field("model", &self.model)
            .finish()
    }
}

impl ResolvedModel {
    fn missing() -> Self {
        Self {
            source: ModelSource::Missing,
            api_key: String::new(),
            base_url: None,
            model: DEFAULT_MODEL.to_string(),
        }
    }

    /// The error shown when no key could be resolved. Ends with
    /// [`NOT_CONFIGURED_MARKER`] so the UI can localize it.
    pub fn not_configured_error(&self) -> String {
        if self.source == ModelSource::User {
            format!("Custom model configuration has no API key ({NOT_CONFIGURED_MARKER})")
        } else {
            format!(
                "No model available: no custom API key and no model gateway key ({NOT_CONFIGURED_MARKER})"
            )
        }
    }
}

/// Resolve the model configuration: user configuration > gateway key (the
/// issuing gateway's URL + key + model, `standard` by default) > not configured
/// (key empty; the default model is kept as a placeholder).
pub fn resolve_config() -> ResolvedModel {
    match model_source() {
        ModelSource::User => ResolvedModel {
            source: ModelSource::User,
            api_key: user_value("ANTHROPIC_API_KEY").unwrap_or_default(),
            base_url: user_value("ANTHROPIC_BASE_URL"),
            model: user_value("ANTHROPIC_MODEL").unwrap_or_else(|| DEFAULT_MODEL.to_string()),
        },
        ModelSource::Gateway => pixie_gateway::current()
            .map(|cfg| ResolvedModel {
                source: ModelSource::Gateway,
                api_key: cfg.key,
                base_url: Some(cfg.url),
                model: cfg.model,
            })
            .unwrap_or_else(ResolvedModel::missing),
        ModelSource::Missing => ResolvedModel::missing(),
    }
}

// ---------------------------------------------------------------------------
// Failed model requests
// ---------------------------------------------------------------------------

/// What kind of thing went wrong when a model request did not answer.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ApiFailureKind {
    /// The endpoint answered with a non-2xx status.
    Http,
    /// The endpoint could not be connected to.
    Network,
    /// The endpoint did not answer in time.
    Timeout,
    /// The answer started and broke off before it was complete.
    Interrupted,
    /// Anything else (e.g. an error event inside the stream).
    Other,
}

impl ApiFailureKind {
    /// Stable label for the UI (`"http"` | `"network"` | `"timeout"` |
    /// `"interrupted"` | `"other"`).
    pub fn label(self) -> &'static str {
        match self {
            ApiFailureKind::Http => "http",
            ApiFailureKind::Network => "network",
            ApiFailureKind::Timeout => "timeout",
            ApiFailureKind::Interrupted => "interrupted",
            ApiFailureKind::Other => "other",
        }
    }
}

/// A model request that failed. Never contains the API key.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ApiFailure {
    pub kind: ApiFailureKind,
    pub status: Option<u16>,
    /// The model endpoint's own wording (one line, bounded), when there is one.
    pub detail: Option<String>,
}

/// One completed tool call of an interrupted turn, as the frontend reports it
/// for a continue (B2). Only finished steps arrive here — dangling calls
/// (started but never answered) are deliberately left out, so a resumed
/// request never carries a `tool_use` without its `tool_result`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ContinuedTool {
    pub id: String,
    pub name: String,
    /// Raw JSON arguments as the frontend received them (`None` = `{}`).
    pub input: Option<String>,
    /// The tool's answer text.
    pub result: Option<String>,
    pub is_error: bool,
}

/// One message of the conversation history the UI reports on send/continue
/// (story S「重启后上下文续上」), so a transcript rebuilt from scratch after a
/// process restart can carry the conversation's past. Mirrors the frontend
/// `Message` minus everything a request never carried: images never reach the
/// engine, thinking is never re-sent (B2 precedent), statuses and usage are
/// UI-only. The frontend sends only completed tool steps — the same filter the
/// B2 continue applies (dangling calls are deliberately left out).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HistoryMessage {
    /// "user" | "assistant"; anything else is skipped when assembling.
    pub role: String,
    /// The message text, exactly as the UI holds it (a KB context wrapper in
    /// old conversations stays — it is part of what the live transcript had).
    pub content: String,
    /// Completed tool steps of an assistant bubble (same shape as the
    /// continue report — see [`ContinuedTool`]).
    pub tools: Vec<ContinuedTool>,
}

impl ApiFailure {
    /// Read `pixie-pi`'s terminal error message. `secret` (the key the request
    /// was sent with) is scrubbed from everything kept.
    pub(crate) fn parse(raw: &str, secret: &str) -> Self {
        let failure = if let Some(rest) = raw.strip_prefix(API_ERROR_PREFIX) {
            let status = rest
                .split(')')
                .next()
                .and_then(|code| code.split_whitespace().next())
                .and_then(|code| code.parse::<u16>().ok());
            let body = rest.split_once("): ").map(|(_, body)| body).unwrap_or(rest);
            Self {
                kind: ApiFailureKind::Http,
                status,
                // Prefer the sentence the endpoint wrote for humans.
                detail: Some(endpoint_message(body).unwrap_or_else(|| brief(body))),
            }
        } else {
            let lower = raw.to_ascii_lowercase();
            let kind = if lower.contains("timed out") || lower.contains("timeout") {
                ApiFailureKind::Timeout
            } else if raw.starts_with("Request failed:") {
                ApiFailureKind::Network
            } else if raw.contains("ended before") {
                ApiFailureKind::Interrupted
            } else {
                ApiFailureKind::Other
            };
            Self {
                kind,
                status: None,
                detail: endpoint_message(raw).or_else(|| Some(brief(raw))),
            }
        };
        failure.without(secret)
    }

    /// Drop every occurrence of `secret` from the detail.
    fn without(mut self, secret: &str) -> Self {
        if secret.chars().count() >= 8 {
            if let Some(detail) = &mut self.detail {
                *detail = detail.replace(secret, "***");
            }
        }
        self
    }

    /// One bounded line for logs and as a fallback for the UI.
    pub fn summary(&self) -> String {
        match (self.kind, self.status, self.detail.as_deref()) {
            (ApiFailureKind::Http, Some(status), Some(detail)) => {
                format!("Anthropic API error ({status}): {detail}")
            }
            (ApiFailureKind::Http, Some(status), None) => {
                format!("Anthropic API error ({status})")
            }
            (_, _, Some(detail)) => detail.to_string(),
            _ => "Model request failed".to_string(),
        }
    }
}

/// The human-readable sentence inside an error body: JSON is searched for the
/// usual message keys (`error.message`, `message`, …) before giving up.
fn endpoint_message(raw: &str) -> Option<String> {
    let value = serde_json::from_str::<serde_json::Value>(raw).ok()?;
    message_in(&value)
}

fn message_in(value: &serde_json::Value) -> Option<String> {
    match value {
        serde_json::Value::String(text) => Some(text.clone()),
        serde_json::Value::Object(map) => {
            for key in ["error", "message", "msg", "detail"] {
                if let Some(found) = map.get(key).and_then(message_in) {
                    return Some(found);
                }
            }
            map.values().find_map(message_in)
        }
        _ => None,
    }
}

/// One line, at most [`MAX_DETAIL_CHARS`] characters.
fn brief(raw: &str) -> String {
    let line = raw.split_whitespace().collect::<Vec<_>>().join(" ");
    line.chars().take(MAX_DETAIL_CHARS).collect()
}

// ---------------------------------------------------------------------------
// BuiltinSession — wraps a pixie_pi::AgentSession
// ---------------------------------------------------------------------------

pub struct BuiltinSession {
    session: AgentSession,
    cancel_token: CancellationToken,
    /// The model configuration this session last ran with.
    config: ResolvedModel,
    /// Per-conversation model override (`None` = the engine-level model).
    model_override: Option<String>,
    /// The last failed model request, for callers that only read the result.
    last_error: Option<String>,
}

/// What ended one pass of [`BuiltinSession::run_round`].
enum RoundOutcome {
    /// The agent loop ran to its end.
    Done,
    /// The turn was cancelled.
    Aborted,
    /// A model request failed.
    Failed(ApiFailure),
}

/// The model for a turn: a per-conversation override wins; the UI's `"builtin"`
/// placeholder and blanks mean "the engine's default".
fn effective_model(model_override: Option<&str>, engine_model: &str) -> String {
    match model_override.map(str::trim) {
        None | Some("") | Some("builtin") => engine_model.to_string(),
        Some(model) => model.to_string(),
    }
}

impl BuiltinSession {
    /// Create a new session running `config` (see [`resolve_config`]).
    pub fn new(
        model: Option<&str>,
        system_prompt: Option<&str>,
        cwd: &str,
        config: &ResolvedModel,
    ) -> Self {
        let model_id = effective_model(model, &config.model);
        let thinking = config.source.thinking();
        let resolved = resolve_builtin_model(&model_id, config.base_url.as_deref(), thinking);
        log::info!(
            "[builtin] new session: model={}, base_url={}, source={:?}, thinking={:?}{}, cwd={}",
            resolved.id,
            resolved.base_url,
            config.source,
            thinking.level,
            if thinking.force_adaptive {
                " (adaptive)"
            } else {
                ""
            },
            cwd
        );

        // No bash/shell tool: it can't run in the Android sandbox. The agent can
        // still read/write/edit/grep/find/ls files rooted at the workspace cwd.
        let mut tools = pixie_pi::tools::select_tools(
            PathBuf::from(cwd),
            &[
                "read".to_string(),
                "edit".to_string(),
                "write".to_string(),
                "grep".to_string(),
                "find".to_string(),
                "ls".to_string(),
            ],
        );
        // Story C: websearch/webfetch (事项 114). Both look the gateway config
        // up at execution time, so a renewed key takes effect at once; the
        // tool names carry no underscore (the frontend's verb/icon map and
        // the i18n vSearch key already reserve exactly these names).
        tools.push(Arc::new(super::web_tools::WebSearchTool));
        tools.push(Arc::new(super::web_tools::WebFetchTool));
        let system = system_prompt
            .unwrap_or(
                "You are a helpful coding assistant. Use the provided tools to read, \
                 edit, write, and search files in the workspace as needed.",
            )
            .to_string();

        let mut session = AgentSession::new(
            PathBuf::from(cwd),
            system,
            resolved,
            thinking.level,
            tools,
            // 主模型请求不许无界等待：黑洞连接（网络切换后的 NAT 残留、静默
            // 断开的 TCP）会挂死整条 SSE 读循环，而会话表锁跨回合持有，同
            // 会话的一切后续回合随之无限期排队。600s 总超时覆盖整条流，与
            // pixie-pi CLI 的先例一致（app.rs 同值）。
            reqwest::Client::builder()
                .timeout(std::time::Duration::from_secs(600))
                .build()
                .unwrap_or_else(|_| reqwest::Client::new()),
        );
        session.api_key = (!config.api_key.is_empty()).then(|| config.api_key.clone());

        Self {
            session,
            cancel_token: CancellationToken::new(),
            config: config.clone(),
            model_override: model.map(str::to_string),
            last_error: None,
        }
    }

    /// Pick up the model configuration that is in effect right now — the user
    /// switched between custom and automatic, or another session renewed the
    /// gateway key — without losing this session's transcript.
    pub fn refresh_config(&mut self, model: Option<&str>) {
        self.apply(resolve_config(), model);
    }

    fn apply(&mut self, config: ResolvedModel, model: Option<&str>) {
        let model_id = effective_model(model, &config.model);
        let thinking = config.source.thinking();
        let resolved = resolve_builtin_model(&model_id, config.base_url.as_deref(), thinking);
        let api_key = (!config.api_key.is_empty()).then(|| config.api_key.clone());
        if self.session.model.id != resolved.id
            || self.session.model.base_url != resolved.base_url
            || self.session.api_key != api_key
        {
            log::info!(
                "[builtin] session now uses model={}, base_url={}, source={:?}",
                resolved.id,
                resolved.base_url,
                config.source
            );
        }
        if self.session.thinking != thinking.level
            || self.session.model.force_adaptive_thinking != thinking.force_adaptive
        {
            log::info!(
                "[builtin] session now thinks with {:?}{} (source={:?})",
                thinking.level,
                if thinking.force_adaptive {
                    " (adaptive)"
                } else {
                    ""
                },
                config.source
            );
        }
        // The model and the thinking level follow the source together: a model
        // reached through the gateway must be asked for adaptive thinking, and
        // the user's own endpoint must not be sent fields it may not know.
        self.session.thinking = thinking.level;
        self.session.model = resolved;
        self.session.api_key = api_key;
        self.config = config;
        self.model_override = model.map(str::to_string);
    }

    /// The last failed model request, if any (see [`ApiFailure::summary`]).
    pub fn last_error(&self) -> Option<&str> {
        self.last_error.as_deref()
    }

    /// Run a single turn: feed the user message to the agent loop and stream its
    /// events to the frontend as `NormalizedEvent`s. Returns the turn's final text.
    pub async fn run_turn(
        &mut self,
        message: &str,
        // TODO: forward image blocks to pixie_pi::UserMessage once its API supports them.
        _images: &[String],
        emit: impl FnMut(NormalizedEvent),
    ) -> Result<(String, bool)> {
        self.run_turn_with_cancel_token(message, _images, CancellationToken::new(), emit)
            .await
    }

    /// Run a turn using a caller-owned cancellation token. Background loops use
    /// this so stop/discard can cancel an in-process builtin turn immediately.
    pub async fn run_turn_with_cancel_token(
        &mut self,
        message: &str,
        // TODO: forward image blocks to pixie_pi::UserMessage once its API supports them.
        _images: &[String],
        cancel_token: CancellationToken,
        mut emit: impl FnMut(NormalizedEvent),
    ) -> Result<(String, bool)> {
        self.cancel_token = cancel_token;
        self.last_error = None;

        // Length of the transcript before this turn, to recognise what the turn added.
        let history_len = self.session.messages.len();
        let prompts = vec![Message::User(UserMessage::text(message))];

        let (final_text, mut had_error, failure) = self.run_passes(prompts, &mut emit).await;

        if let Some((failure, renew_error)) = failure {
            // `pixie-pi` ends the turn without any text when a request fails.
            // Say so, or the user only sees an empty "done" reply.
            had_error = true;
            self.forget_failed_tail(history_len);
            self.last_error = Some(failure.summary());
            log::error!("[builtin] model request failed: {}", failure.summary());
            emit(NormalizedEvent::ApiError {
                failure,
                renew_error,
            });
        }

        log::info!(
            "[builtin] turn finished: final_text_len={}, had_error={}",
            final_text.len(),
            had_error
        );

        if !had_error {
            emit(NormalizedEvent::Final {
                text: final_text.clone(),
            });
        }

        Ok((final_text, had_error))
    }

    /// Resume an interrupted or failed turn (B2 一键继续). The frontend reports
    /// the turn's user prompt, the text the reply had already streamed, and the
    /// tool steps that finished; this rebuilds the request context so the model
    /// continues where it broke off instead of starting over:
    /// - the streamed text is re-seeded as an assistant prefix, so the response
    ///   is only the continuation — the frontend appends it to the same bubble;
    /// - tool steps that already ran keep their answers in the context and are
    ///   never re-executed;
    /// - steps that were started but never answered are dropped, so no
    ///   `tool_use` without a `tool_result` reaches the API;
    /// - thinking is never re-sent: the seeded prefix is plain text, and the
    ///   model decides afresh whether to think or call tools again.
    ///
    /// `history` is the conversation history the UI reports (story S). It
    /// re-aligns the transcript with what the user sees (story X: deletions
    /// are UI-view-only and never reach the backend). A transcript that holds
    /// nothing of its own — a cold session after a process restart, or one
    /// whose previous continue failed and rolled all the way back — is seeded
    /// from it, so the resumed request carries the conversation's past. A
    /// transcript that has drifted from the view — the turn to continue is
    /// not in it (D1: the interrupted question was dropped as unanswered
    /// while the record was seeded) — is rebuilt from the report: the report
    /// becomes the new baseline and later requests run on what the UI shows.
    /// A live transcript that still holds the turn keeps its turns as the
    /// authority (its turns are the session's own; live resume, B2
    /// semantics) — the report only trims its front down to where the view
    /// starts, so rounds the UI deleted before the turn stop riding along as
    /// context. A report that is absent, empty, or assembles to nothing all
    /// mean the same thing: ahead of the turn the UI shows nothing, so the
    /// baseline ahead of it is empty too (a first-message continue has no
    /// rounds to report).
    ///
    /// Returns only the continuation's text (the prefix is not repeated).
    pub async fn run_turn_continue(
        &mut self,
        prompt: &str,
        prefix: &str,
        tools: &[ContinuedTool],
        history: &[HistoryMessage],
        cancel_token: CancellationToken,
        mut emit: impl FnMut(NormalizedEvent),
    ) -> Result<(String, bool)> {
        self.cancel_token = cancel_token;
        self.last_error = None;

        let pre_len = self.session.messages.len();
        // Where the seeded history ends: the prompt search must not reach into
        // it (an older turn may repeat the exact same prompt text).
        let mut search_from = 0usize;
        // Does the transcript still hold the turn to continue?
        let turn_found = continue_turn_end(&self.session.messages, prompt, 0).is_some();
        // The view ahead of the turn, assembled from the report. An absent or
        // empty report — or one that assembles to nothing — all mean the same
        // thing: ahead of the turn the UI shows nothing, so the baseline
        // ahead of it is empty.
        let (view, skipped) = assemble_history(history);
        if skipped > 0 {
            log::warn!(
                "[builtin] continue history seed: skipped {} unusable entries",
                skipped
            );
        }
        if turn_found {
            // Live resume (B2): the record keeps its own turns — but rounds
            // the UI deleted ahead of the turn (story X) must not ride along
            // as context, so the record is trimmed in front down to where the
            // view starts.
            match view.first() {
                // The view's first user entry locates that start; rposition
                // takes the last match (trim less, not more, when an older
                // round repeats the same text); not found → leave the record
                // alone (conservative).
                Some(Message::User(u)) => {
                    let head = u.text_content();
                    if let Some(i) = last_user_text_index(&self.session.messages, &head) {
                        self.session.messages.drain(..i);
                    }
                }
                // Nothing ahead of the turn in the view (an absent or empty
                // report, or one that assembles to nothing): the baseline
                // ahead of the turn is empty, so everything ahead of it goes.
                None => {
                    if let Some(i) = last_user_text_index(&self.session.messages, prompt) {
                        self.session.messages.drain(..i);
                    }
                }
                // A view that does not start with a user entry cannot locate
                // a front to trim: leave the record alone (conservative).
                Some(_) => {}
            }
        } else {
            // Cold shape or a drifted record (D1): the report is the new
            // baseline — rebuild the transcript from it, so this request and
            // every later one run on what the UI shows, not on a record the
            // UI has moved past. Clearing is a no-op in the cold shape; an
            // empty view clears too (the baseline ahead of the turn is
            // empty).
            if !view.is_empty() {
                log::info!(
                    "[builtin] continue history seed: {} entries -> {} transcript messages",
                    history.len(),
                    view.len()
                );
            }
            self.session.messages.clear();
            self.session.messages.extend(view);
            search_from = self.session.messages.len();
        }

        // Where the attempt starts from — the record the gate aligned. A
        // failure rolls back to this boundary (see the rollback below).
        let aligned_len = self.session.messages.len();

        let _history_len = self.seed_continue_turn(prompt, prefix, tools, search_from);

        // The turn's context is already in the transcript, so the pass loop is
        // started without a new prompt — an empty prompt list makes the agent
        // loop continue from where the transcript ends.
        let (final_text, mut had_error, failure) = self.run_passes(Vec::new(), &mut emit).await;

        if let Some((failure, renew_error)) = failure {
            had_error = true;
            // The resume request failed before producing anything: roll the
            // transcript back to where the attempt started, so the next
            // attempt starts clean — including a history seeded this call, so
            // a retry re-seeds it from the fresh report instead of stacking
            // onto a half state. The boundary is the smaller of the pre-call
            // length and the aligned length: a record the gate rebuilt or
            // trimmed must not keep a half-finished turn past its aligned
            // state (a rebuilt turn with tool steps is longer than what it
            // replaced, so truncating to `pre_len` alone would cut inside the
            // turn and strand tool calls without answers), while a cold
            // re-seed still rolls all the way back to empty.
            self.session.messages.truncate(pre_len.min(aligned_len));
            self.last_error = Some(failure.summary());
            log::error!("[builtin] continue request failed: {}", failure.summary());
            emit(NormalizedEvent::ApiError {
                failure,
                renew_error,
            });
        } else {
            // Seeding leaves the prefix and the continuation as two adjacent
            // assistant messages (the agent loop appends a fresh slot); fold
            // them back together so the next request stays well-formed.
            merge_consecutive_assistants(&mut self.session.messages);
        }

        log::info!(
            "[builtin] continue finished: final_text_len={}, had_error={}",
            final_text.len(),
            had_error
        );

        if !had_error {
            emit(NormalizedEvent::Final {
                text: final_text.clone(),
            });
        }

        Ok((final_text, had_error))
    }

    /// The pass loop shared by fresh turns and continuations: pass 1 runs the
    /// round with `prompts`; pass 2 only happens when a rejected gateway key
    /// was swapped for a fresh one, and continues the same turn without
    /// re-sending any prompt. Returns the turn's final text, whether it
    /// errored, and — on error — the failure plus any key-renewal detail for
    /// the caller to report and to clean the transcript up after.
    async fn run_passes(
        &mut self,
        prompts: Vec<Message>,
        emit: &mut impl FnMut(NormalizedEvent),
    ) -> (String, bool, Option<(ApiFailure, Option<String>)>) {
        let mut final_text = String::new();
        let mut had_error = false;
        let mut renew_error: Option<GatewayFailure> = None;

        let mut pass = 0;
        let failure = loop {
            let round_prompts = if pass == 0 {
                prompts.clone()
            } else {
                Vec::new()
            };
            pass += 1;
            match self
                .run_round(round_prompts, &mut final_text, &mut had_error, emit)
                .await
            {
                RoundOutcome::Done | RoundOutcome::Aborted => break None,
                RoundOutcome::Failed(failure) => {
                    if pass == 1
                        && self
                            .swap_rejected_gateway_key(&failure, &mut renew_error)
                            .await
                    {
                        continue;
                    }
                    break Some(failure);
                }
            }
        };

        (
            final_text,
            had_error,
            failure.map(|f| (f, renew_error.map(|e| e.message))),
        )
    }

    /// One pass of the agent loop for the current turn. `prompts` is the user's
    /// message on the first pass and empty on a retry.
    async fn run_round(
        &mut self,
        prompts: Vec<Message>,
        final_text: &mut String,
        had_error: &mut bool,
        emit: &mut impl FnMut(NormalizedEvent),
    ) -> RoundOutcome {
        let model_id = self.session.model.id.clone();

        // `run` clones the live transcript into the loop; the loop appends to its
        // copy and ends with `AgentEnd { messages }`. We capture that final
        // transcript and write it back so the next turn has the full history.
        let mut stream = self.session.run(prompts, self.cancel_token.clone());

        let mut final_messages: Option<Vec<Message>> = None;
        let mut failure: Option<ApiFailure> = None;

        // Emit each event IMMEDIATELY via the caller's closure so deltas reach
        // the frontend in real time — NOT buffered in a channel until the turn
        // ends (which caused the long "no response" gap before text appeared).
        while let Some(ev) = stream.next().await {
            // A failed request arrives as a terminal error message that carries
            // no text. Remember it and let the loop finish: it still ends with
            // the transcript, and whether to retry is decided by the caller.
            if let AgentEvent::MessageUpdate {
                event: AssistantMessageEvent::Error { reason, message },
            } = &ev
            {
                if *reason == StopReason::Error {
                    let raw = message.error_message.as_deref().unwrap_or("Unknown error");
                    failure = Some(ApiFailure::parse(raw, &self.config.api_key));
                }
            }
            map_agent_event(&ev, &model_id, final_text, had_error, &mut *emit);
            if let AgentEvent::AgentEnd { messages } = &ev {
                final_messages = Some(messages.clone());
            }
        }

        // Write the authoritative transcript back for multi-turn continuity.
        if let Some(msgs) = final_messages {
            self.session.messages = msgs;
        }

        if self.cancel_token.is_cancelled() {
            self.repair_aborted_tail(final_text);
            RoundOutcome::Aborted
        } else if let Some(failure) = failure {
            RoundOutcome::Failed(failure)
        } else {
            RoundOutcome::Done
        }
    }

    /// Put the transcript tail back into a shape the next turn can pick up
    /// after a cancelled round. A manual stop counts as a normal completion,
    /// so what streamed must stay usable as context — but the aborted agent
    /// loop leaves two problems behind:
    /// - tool calls whose execution never ran (the loop stops between tools),
    ///   which the next request cannot serialize — every `tool_use` needs an
    ///   answer — so they are dropped, keeping the answered ones;
    /// - a trailing assistant slot emptied by pixie-pi on abort (it drops the
    ///   partial text and returns an empty terminal message), which is
    ///   refilled with what streamed so the model knows its reply was cut
    ///   short instead of never having spoken.
    ///
    /// A turn that had already finished when the cancel arrived (all tool
    /// calls answered, text in place) is left untouched.
    fn repair_aborted_tail(&mut self, final_text: &str) {
        // Tool calls that got an answer keep their block; the rest are dropped.
        drop_dangling_tool_calls(&mut self.session.messages);
        // Restore what streamed into an emptied trailing assistant slot. An
        // empty slot with nothing streamed stays — it carries no blocks and is
        // skipped when the next request is built.
        if !final_text.is_empty() {
            if let Some(Message::Assistant(a)) = self.session.messages.last_mut() {
                if a.content.is_empty() {
                    a.content = vec![ContentBlock::Text {
                        text: final_text.to_string(),
                    }];
                }
            }
        }
    }

    /// The gateway rejected the key this session ran with (expired / disabled /
    /// out of quota): claim a fresh one, switch to it and report `true` so the
    /// failed request is retried once. `false` when this session is not on a
    /// gateway key, the error says otherwise, the user stopped the turn, or the
    /// swap failed — then the old key stays in place and `renew_error` says why.
    async fn swap_rejected_gateway_key(
        &mut self,
        failure: &ApiFailure,
        renew_error: &mut Option<GatewayFailure>,
    ) -> bool {
        if self.config.source != ModelSource::Gateway
            || !pixie_gateway::should_renew(failure.status, failure.detail.as_deref())
            || self.cancel_token.is_cancelled()
        {
            return false;
        }
        match pixie_gateway::renew_if_still(&self.config.api_key).await {
            Ok(fresh) => {
                log::info!(
                    "[builtin] gateway key rejected (status={:?}); swapped in {} and retrying once",
                    failure.status,
                    mask_key(&fresh.key)
                );
                // Drop the empty assistant slot of the failed request so the
                // retry continues from where the turn broke off.
                if matches!(
                    self.session.messages.last(),
                    Some(Message::Assistant(a)) if a.stop_reason == StopReason::Error
                ) {
                    self.session.messages.pop();
                }
                let model_override = self.model_override.clone();
                self.apply(resolve_config(), model_override.as_deref());
                true
            }
            Err(err) => {
                log::warn!(
                    "[builtin] gateway key rejected (status={:?}) but it could not be swapped: {}",
                    failure.status,
                    err
                );
                *renew_error = Some(err);
                false
            }
        }
    }

    /// After a failed turn, drop what it left dangling at the end of the
    /// transcript: the empty assistant slot of the failed request, and — when
    /// the turn produced nothing else — the prompt nobody answered.
    fn forget_failed_tail(&mut self, history_len: usize) {
        let messages = &mut self.session.messages;
        if matches!(
            messages.last(),
            Some(Message::Assistant(a)) if a.stop_reason == StopReason::Error
        ) {
            messages.pop();
        }
        if messages.len() == history_len + 1 && matches!(messages.last(), Some(Message::User(_))) {
            messages.truncate(history_len);
        }
    }

    /// Story S: seed an EMPTY transcript from the UI-reported conversation
    /// history, so a request built after a process restart (or after a turn
    /// rolled all the way back) carries the conversation's past. A transcript
    /// that already holds anything is the authority — it is left untouched,
    /// and the report is ignored (the warm path is unchanged; the frontend
    /// always reports its history, and the backend decides when it matters).
    ///
    /// Returns the number of transcript messages added (0 = nothing seeded:
    /// the transcript was not empty, or the report mapped to nothing).
    pub fn seed_history_if_empty(&mut self, history: &[HistoryMessage]) -> usize {
        if !self.session.messages.is_empty() {
            return 0;
        }
        let (seeded, skipped) = assemble_history(history);
        if skipped > 0 {
            log::warn!(
                "[builtin] history seed: skipped {} unusable entries",
                skipped
            );
        }
        if seeded.is_empty() {
            return 0;
        }
        log::info!(
            "[builtin] history seed: {} entries -> {} transcript messages",
            history.len(),
            seeded.len()
        );
        self.session.messages.extend(seeded);
        self.session.messages.len()
    }

    /// Rebuild the transcript so it ends where the interrupted turn broke off,
    /// ready for a continuation request. Returns the transcript length BEFORE
    /// seeding, so a failed resume can roll everything back.
    ///
    /// Two shapes, depending on whether this session still holds the turn:
    /// - **Live session** (`base` found): the prompt is located in the
    ///   transcript; the transcript is cut at the end of the target turn —
    ///   its completed tool work is kept, its own text tail is dropped (the
    ///   fresh prefix replaces it), and dangling tool calls go. Everything
    ///   past the turn goes with it: the UI deletes messages in its own view
    ///   only and never tells the backend, so a continue re-aligns the
    ///   transcript to what the user sees (story X).
    /// - **Cold session** (prompt not found — e.g. the process restarted and
    ///   the transcript was rebuilt empty): the turn is reconstructed from
    ///   what the frontend reports — the prompt, one assistant message with
    ///   all completed tool calls, their answers, then the prefix.
    ///
    /// `search_from` is the length of any history seeded from the UI's report
    /// before this call (story S): the prompt search starts there, so an older
    /// turn in the seeded history that repeats the exact same text cannot be
    /// mistaken for this turn's own context — with a seeded history the turn
    /// is not in the transcript at all, and the cold shape is forced.
    ///
    /// Thinking is never seeded in either shape.
    fn seed_continue_turn(
        &mut self,
        prompt: &str,
        prefix: &str,
        tools: &[ContinuedTool],
        search_from: usize,
    ) -> usize {
        let history_len = self.session.messages.len();

        if let Some(turn_end) = continue_turn_end(&self.session.messages, prompt, search_from) {
            // Live session: cut the transcript at the end of the target turn.
            // Only the turn's own tail goes — the text-only assistant whose
            // text the fresh prefix replaces (so a second continue after a
            // failed one cannot stack the prefix twice) — plus dangling tool
            // calls. Everything past the turn goes with it: the UI deletes
            // messages in its own view only (the backend is never told), so
            // the continue re-aligns the transcript to the UI's view (story
            // X) — turns the user no longer sees must not linger as context.
            let messages = &mut self.session.messages;
            messages.truncate(turn_end);
            drop_dangling_tool_calls(messages);
        } else {
            // Cold session: reconstruct the turn from the frontend's report.
            let messages = &mut self.session.messages;
            messages.push(Message::User(UserMessage::text(prompt)));
            push_tool_steps(messages, tools);
        }

        if !prefix.is_empty() {
            push_assistant_text(&mut self.session.messages, prefix);
        }

        history_len
    }
}

/// Where a continue's target turn ends in the transcript, without touching
/// it (the walk the live seed cut applies, extracted so the cut reads as one
/// named step). The prompt is located from `search_from` up (an older
/// turn may repeat the exact same prompt text), then the walk moves forward
/// over the turn's completed tool work — assistant messages that carried
/// tool calls plus their answers — and stops at the first text-only
/// assistant: the turn's own reply, whose text a fresh prefix replaces.
/// Returns that message's index (equal to the transcript length when the
/// turn broke off before any text streamed), or `None` when the prompt is
/// not in the transcript (cold shape: the turn is reconstructed from the
/// frontend's report instead).
fn continue_turn_end(messages: &[Message], prompt: &str, search_from: usize) -> Option<usize> {
    let base = messages[search_from..]
        .iter()
        .rposition(|m| matches!(m, Message::User(u) if u.text_content() == prompt))
        .map(|i| i + search_from)?;
    let mut idx = base + 1;
    while idx < messages.len() {
        match &messages[idx] {
            Message::Assistant(a)
                if a.content
                    .iter()
                    .any(|c| matches!(c, ContentBlock::ToolCall { .. })) =>
            {
                idx += 1;
                while idx < messages.len() && matches!(messages[idx], Message::ToolResult(_)) {
                    idx += 1;
                }
            }
            _ => break,
        }
    }
    Some(idx)
}

/// The last user turn whose text is exactly `text`, by index — the locate
/// step behind the continue front-trim in `run_turn_continue` (story X/D1
/// alignment): the view's first kept round finds where the record must start.
fn last_user_text_index(messages: &[Message], text: &str) -> Option<usize> {
    messages
        .iter()
        .rposition(|m| matches!(m, Message::User(u) if u.text_content() == text))
}

/// Append the transcript pair completed tool steps map to: one assistant
/// message carrying every `tool_use` block, then each step's `tool_result`
/// answer — the shape a live turn produces. B2's continue seed and story S's
/// history assembly share this mapping (同形,提取公用).
fn push_tool_steps(messages: &mut Vec<Message>, tools: &[ContinuedTool]) {
    if tools.is_empty() {
        return;
    }
    messages.push(Message::Assistant(AssistantMessage {
        content: tools
            .iter()
            .map(|t| ContentBlock::ToolCall {
                id: t.id.clone(),
                name: t.name.clone(),
                arguments: t
                    .input
                    .as_deref()
                    .and_then(|raw| serde_json::from_str(raw).ok())
                    .unwrap_or_else(|| serde_json::Value::Object(Default::default())),
            })
            .collect(),
        ..AssistantMessage::empty()
    }));
    for t in tools {
        messages.push(Message::ToolResult(ToolResultMessage {
            tool_call_id: t.id.clone(),
            tool_name: t.name.clone(),
            content: vec![ToolResultContent::text(
                t.result.clone().unwrap_or_default(),
            )],
            is_error: t.is_error,
            timestamp: now_ms(),
        }));
    }
}

/// Append an assistant text block: a re-seeded reply prefix (B2) or a history
/// entry's text (story S).
fn push_assistant_text(messages: &mut Vec<Message>, text: &str) {
    messages.push(Message::Assistant(AssistantMessage {
        content: vec![ContentBlock::Text {
            text: text.to_string(),
        }],
        ..AssistantMessage::empty()
    }));
}

/// Story S: map the UI-reported conversation history to transcript messages,
/// in the UI's order. Skipped, with a count the caller logs:
/// - "system" entries (and any unknown role) — a request never carried them;
/// - user turns with no text;
/// - assistant bubbles with neither text nor completed tools — a pure failure
///   bubble is a UI affordance, not conversation content.
///
/// A user turn the model never answered is dropped, mirroring how a live
/// session rolls a failed turn back ([`BuiltinSession::forget_failed_tail`]):
/// it is exactly the entry left behind when nothing answered it, and two
/// adjacent user turns are a shape live turns never produce (the turn being
/// sent, or the reconstructed turn of a continue, always follows the report).
/// Thinking is never assembled (B2 precedent).
/// Returns the messages and the number of skipped entries.
fn assemble_history(history: &[HistoryMessage]) -> (Vec<Message>, usize) {
    let mut messages = Vec::new();
    let mut skipped = 0usize;
    // The most recent user turn not yet answered; dropped when another user
    // turn arrives or the report ends.
    let mut pending_user: Option<String> = None;
    for msg in history {
        match msg.role.as_str() {
            "user" => {
                if msg.content.trim().is_empty() {
                    skipped += 1;
                    continue;
                }
                pending_user = Some(msg.content.clone());
            }
            "assistant" => {
                let has_tools = !msg.tools.is_empty();
                if msg.content.trim().is_empty() && !has_tools {
                    skipped += 1;
                    continue;
                }
                if let Some(text) = pending_user.take() {
                    messages.push(Message::User(UserMessage::text(&text)));
                }
                push_tool_steps(&mut messages, &msg.tools);
                if !msg.content.trim().is_empty() {
                    push_assistant_text(&mut messages, &msg.content);
                }
            }
            _ => skipped += 1,
        }
    }
    (messages, skipped)
}

/// Drop every `tool_use` block that never received a `tool_result`: a request
/// the API would reject. Answers that exist keep their call; a tool call that
/// was interrupted before it ran is removed — on resume the model decides
/// afresh whether to issue it again.
fn drop_dangling_tool_calls(messages: &mut [Message]) {
    let answered: HashSet<String> = messages
        .iter()
        .filter_map(|m| match m {
            Message::ToolResult(t) => Some(t.tool_call_id.clone()),
            _ => None,
        })
        .collect();
    for m in messages {
        if let Message::Assistant(a) = m {
            a.content.retain(
                |c| !matches!(c, ContentBlock::ToolCall { id, .. } if !answered.contains(id)),
            );
        }
    }
}

/// Fold adjacent assistant messages into one. Resume seeding leaves the old
/// prefix and the new continuation as two assistant slots in a row, which the
/// API would reject as consecutive assistant turns. The prefix keeps its place
/// at the head of the merged content; the continuation contributes the rest —
/// minus its thinking blocks, which must lead an assistant message and so have
/// no valid spot behind the prefix (thinking is not re-sent on resume anyway).
/// The continuation's stop reason and usage win: they describe how the turn as
/// a whole ended.
fn merge_consecutive_assistants(messages: &mut Vec<Message>) {
    let mut i = 0;
    while i + 1 < messages.len() {
        let mergeable = matches!(
            (&messages[i], &messages[i + 1]),
            (Message::Assistant(_), Message::Assistant(_))
        );
        if !mergeable {
            i += 1;
            continue;
        }
        {
            let (head, tail) = messages.split_at_mut(i + 1);
            let (Message::Assistant(prev), Message::Assistant(next)) =
                (head.last_mut().unwrap(), &tail[0])
            else {
                unreachable!("both slots checked as assistants above");
            };
            let mut content = std::mem::take(&mut prev.content);
            content.extend(
                next.content
                    .iter()
                    .filter(|c| !matches!(c, ContentBlock::Thinking { .. }))
                    .cloned(),
            );
            prev.content = content;
            prev.stop_reason = next.stop_reason;
            prev.error_message = next.error_message.clone();
            prev.usage = next.usage.clone();
            if !next.model.is_empty() {
                prev.model = next.model.clone();
            }
            if next.response_id.is_some() {
                prev.response_id = next.response_id.clone();
            }
            prev.timestamp = next.timestamp;
        }
        messages.remove(i + 1);
    }
}

// ---------------------------------------------------------------------------
// Session map (shared state)
// ---------------------------------------------------------------------------

pub type BuiltinSessionMap = Arc<Mutex<HashMap<String, BuiltinSession>>>;

pub fn init_builtin_sessions() -> BuiltinSessionMap {
    Arc::new(Mutex::new(HashMap::new()))
}

// ---------------------------------------------------------------------------
// Engine check / probe / models
// ---------------------------------------------------------------------------

/// "Available" means a model is reachable in principle — an API key is
/// configured (the user's own or the gateway's). There is no external binary.
pub async fn check_available() -> EngineStatus {
    let config = resolve_config();
    let available = !config.api_key.is_empty();
    let error = if available {
        None
    } else {
        log::warn!("[builtin] no API key: {}", config.not_configured_error());
        Some(config.not_configured_error())
    };
    EngineStatus::basic(
        "builtin",
        engine_display_name(),
        available,
        Some("builtin".to_string()),
        None,
        error,
    )
}

// ---------------------------------------------------------------------------
// Model catalog
// ---------------------------------------------------------------------------

/// How long a fetched user catalog stays cached (story E: 60 s, keyed by the
/// configuration it was fetched for; a Settings save drops it).
#[cfg(not(test))]
const CATALOG_TTL: std::time::Duration = std::time::Duration::from_secs(60);
#[cfg(test)]
const CATALOG_TTL: std::time::Duration = std::time::Duration::from_millis(300);

/// Network budget for one catalog request; past it the catalog counts as
/// failed — the picker stays hidden, nothing surfaces as an error.
#[cfg(not(test))]
const CATALOG_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(8);
#[cfg(test)]
const CATALOG_TIMEOUT: std::time::Duration = std::time::Duration::from_millis(500);

/// The `anthropic-version` the catalog request carries — the same value the
/// chat requests send (pixie-pi's private `ANTHROPIC_VERSION`).
const ANTHROPIC_VERSION: &str = "2023-06-01";

/// The configuration a cached catalog was fetched against. Serving one
/// configuration's catalog for another would show models the current
/// endpoint never listed, so a cache lookup requires an exact match.
#[derive(Clone, PartialEq, Eq, Debug)]
struct CatalogKey {
    source: ModelSource,
    base_url: Option<String>,
    api_key: String,
}

impl CatalogKey {
    fn of(config: &ResolvedModel) -> Self {
        Self {
            source: config.source,
            base_url: config.base_url.clone(),
            api_key: config.api_key.clone(),
        }
    }
}

/// The last successfully fetched catalog of the user's own endpoint.
struct CachedCatalog {
    key: CatalogKey,
    fetched_at: std::time::Instant,
    models: Vec<(String, String)>,
}

fn catalog_cache() -> &'static std::sync::Mutex<Option<CachedCatalog>> {
    static CACHE: std::sync::Mutex<Option<CachedCatalog>> = std::sync::Mutex::new(None);
    &CACHE
}

/// The user changed their model configuration (a Settings save, which reaches
/// [`crate::set_engine_model_config`]): drop the cached catalog so the next
/// `list_models` fetches afresh. No engine or app restart involved.
pub fn invalidate_model_catalog() {
    if let Ok(mut cache) = catalog_cache().lock() {
        *cache = None;
    }
}

/// What the user can pick from, per source:
///
/// - nothing configured → none — the picker stays hidden;
/// - a gateway key → the single alias the key was issued with (a real gateway
///   directory would be a cross-repo contract change; ≤1 hides the picker);
/// - the user's own endpoint → what `GET {BASE_URL}/v1/models` lists, deduped.
///   A request that fails, times out, or answers without a model list counts
///   as no models: the picker stays hidden and nothing surfaces as an error
///   (fail-closed — the chat itself is untouched).
///
/// Successes are cached for [`CATALOG_TTL`]; `refresh` skips the cache (the
/// app coming back to the foreground uses it to re-check once, lazily — no
/// polling).
pub async fn list_models(refresh: bool) -> Vec<(String, String)> {
    let config = resolve_config();
    match config.source {
        ModelSource::Missing => Vec::new(),
        ModelSource::Gateway => {
            let alias = config.model.clone();
            vec![(alias.clone(), alias)]
        }
        ModelSource::User => user_catalog(&config, refresh).await,
    }
}

/// The user's own endpoint: the cached catalog when it is fresh and was
/// fetched for exactly this configuration, otherwise a fetch.
async fn user_catalog(config: &ResolvedModel, refresh: bool) -> Vec<(String, String)> {
    let key = CatalogKey::of(config);
    if !refresh {
        if let Ok(cache) = catalog_cache().lock() {
            if let Some(cached) = cache.as_ref() {
                if cached.key == key && cached.fetched_at.elapsed() < CATALOG_TTL {
                    return cached.models.clone();
                }
            }
        }
    }
    let models = fetch_catalog(config).await;
    if !models.is_empty() {
        // Only successes are cached: an empty or failed listing must not keep
        // the picker hidden past the next refresh trigger.
        if let Ok(mut cache) = catalog_cache().lock() {
            *cache = Some(CachedCatalog {
                key,
                fetched_at: std::time::Instant::now(),
                models: models.clone(),
            });
        }
    }
    models
}

/// `GET {BASE_URL}/v1/models`, authenticated like a chat request: both the
/// `x-api-key` header and the `anthropic-version` header are sent. Anything
/// but a 2xx JSON reply with a `data` array of model ids — unreachable, slow,
/// 404/405, not JSON, no list — is an empty catalog: the upstream may simply
/// not support listing models.
async fn fetch_catalog(config: &ResolvedModel) -> Vec<(String, String)> {
    let base_url = config
        .base_url
        .as_deref()
        .map(str::trim)
        .filter(|base| !base.is_empty())
        .unwrap_or(DEFAULT_BASE_URL);
    let url = format!("{}/v1/models", base_url.trim_end_matches('/'));
    let client = reqwest::Client::builder()
        .timeout(CATALOG_TIMEOUT)
        .build()
        .unwrap_or_else(|_| reqwest::Client::new());
    let request = client
        .get(&url)
        .header("x-api-key", &config.api_key)
        .header("anthropic-version", ANTHROPIC_VERSION);
    let response = match request.send().await {
        Ok(response) => response,
        Err(err) => {
            log::warn!("[builtin] model catalog request failed: {err}");
            return Vec::new();
        }
    };
    if !response.status().is_success() {
        log::warn!("[builtin] model catalog: HTTP {}", response.status());
        return Vec::new();
    }
    let body: serde_json::Value = match response.json().await {
        Ok(body) => body,
        Err(err) => {
            log::warn!("[builtin] model catalog reply is not JSON: {err}");
            return Vec::new();
        }
    };
    let Some(entries) = body.get("data").and_then(|data| data.as_array()) else {
        log::warn!("[builtin] model catalog reply carries no data array");
        return Vec::new();
    };
    let mut seen = std::collections::HashSet::new();
    let mut models = Vec::new();
    for entry in entries {
        let Some(id) = entry
            .get("id")
            .and_then(|id| id.as_str())
            .map(str::trim)
            .filter(|id| !id.is_empty())
        else {
            continue;
        };
        if !seen.insert(id.to_string()) {
            continue;
        }
        models.push((id.to_string(), id.to_string()));
    }
    log::info!(
        "[builtin] model catalog: {} model(s) listed by {base_url}",
        models.len()
    );
    models
}

pub fn engine_display_name() -> &'static str {
    "Builtin"
}

// ---------------------------------------------------------------------------
// AgentEvent → NormalizedEvent mapping
// ---------------------------------------------------------------------------

/// Map one pixie-pi [`AgentEvent`] to zero or more [`NormalizedEvent`]s, sending
/// them on `tx`. Updates `final_text` / `had_error` for the caller.
fn map_agent_event(
    ev: &AgentEvent,
    model_id: &str,
    final_text: &mut String,
    had_error: &mut bool,
    emit: &mut impl FnMut(NormalizedEvent),
) {
    match ev {
        // Live text/thinking deltas → stream straight through AND accumulate
        // into final_text so the command return value contains the full
        // response even when MessageEnd.text_content() is empty.
        AgentEvent::MessageUpdate { event } => match event {
            AssistantMessageEvent::TextDelta { delta, .. } => {
                final_text.push_str(delta);
                emit(NormalizedEvent::TextDelta {
                    text: delta.clone(),
                    event_type: "delta",
                });
            }
            AssistantMessageEvent::ThinkingDelta { .. } => {
                // Thinking deltas not accumulated into final_text
            }
            // The "Done" / "Error" stop events carry the full assembled
            // AssistantMessage — extract text here as a fallback when the
            // API doesn't stream TextDelta events (e.g. glm via Anthropic-
            // compatible endpoint).
            AssistantMessageEvent::Done { message, .. }
            | AssistantMessageEvent::Error { message, .. } => {
                let text = message.text_content();
                if !text.is_empty() && final_text.is_empty() {
                    *final_text = text.clone();
                }
                if !text.is_empty() {
                    emit(NormalizedEvent::TextDelta {
                        text,
                        event_type: "final",
                    });
                }
            }
            _ => {}
        },

        // Tool call starts (the result content arrives later in TurnEnd).
        AgentEvent::ToolExecutionStart {
            tool_call_id,
            tool_name,
            args,
        } => {
            emit(NormalizedEvent::Tool(ToolEvent {
                id: tool_call_id.clone(),
                kind: ToolEventKind::Start {
                    name: Some(tool_name.clone()),
                    input: Some(args.to_string()),
                },
            }));
        }

        // End of an assistant turn: emit a Result event per tool call, carrying
        // its content. (ToolExecutionEnd only has is_error, no content.)
        AgentEvent::TurnEnd { tool_results, .. } => {
            for r in tool_results {
                let text = r
                    .content
                    .iter()
                    .filter_map(|c| match c {
                        ToolResultContent::Text { text } => Some(text.as_str()),
                        ToolResultContent::Image { .. } => None,
                    })
                    .collect::<Vec<_>>()
                    .join("\n");
                emit(NormalizedEvent::Tool(ToolEvent {
                    id: r.tool_call_id.clone(),
                    kind: ToolEventKind::Result {
                        content: Some(text),
                        is_error: r.is_error,
                    },
                }));
            }
        }

        AgentEvent::Usage(u) => {
            emit(NormalizedEvent::Usage(UsageInfo {
                kind: "turn",
                input_tokens: u.input,
                output_tokens: u.output,
                cache_read_tokens: u.cache_read,
                cache_creation_tokens: u.cache_write,
                cost_usd: None,
                duration_ms: None,
                num_turns: None,
                model: Some(model_id.to_string()),
                stop_reason: None,
            }));
        }

        // Remember the latest assistant text as the turn's final answer.
        AgentEvent::MessageEnd(Message::Assistant(a)) => {
            let t = a.text_content();
            if !t.is_empty() {
                *final_text = t;
            }
        }

        AgentEvent::Error(msg) => {
            log::error!("[builtin] agent loop error: {}", msg);
            *had_error = true;
            emit(NormalizedEvent::Error {
                message: msg.clone(),
            });
        }

        // Turn terminator — nothing to emit; the caller writes the carried
        // transcript back from the event itself.

        // AgentStart / TurnStart / MessageStart / ToolExecutionEnd — nothing to emit.
        _ => {}
    }
}

/// Resolve the model from a model ID + base URL, thinking as `thinking` says.
/// For the builtin engine, we use the provided model ID directly (no registry lookup).
/// The model ID should already be resolved to a real Anthropic model ID by the caller.
fn resolve_builtin_model(model_id: &str, base_url: Option<&str>, thinking: ThinkingMode) -> Model {
    // Resolve base_url with fallback chain
    let base_url = base_url
        .map(|u| u.trim().trim_end_matches('/').to_string())
        .unwrap_or_else(|| {
            env_value("ANTHROPIC_BASE_URL")
                .map(|u| u.trim().trim_end_matches('/').to_string())
                .filter(|u| !u.is_empty())
                .unwrap_or_else(|| DEFAULT_BASE_URL.to_string())
        });

    log::info!(
        "[builtin] resolving model: id={}, base_url={:?}",
        model_id,
        base_url
    );

    Model {
        id: model_id.to_string(),
        provider: "anthropic".to_string(),
        api: Api::AnthropicMessages,
        max_tokens: 64_000,
        context_window: 200_000,
        base_url,
        reasoning: true, // Enable reasoning for better performance
        force_adaptive_thinking: thinking.force_adaptive,
        supports_temperature: false,
        input_cost_per_mtok: 3.0,
        output_cost_per_mtok: 15.0,
        cache_read_cost_per_mtok: 0.30,
        cache_write_cost_per_mtok: 3.75,
    }
}

#[cfg(test)]
mod tests {
    use super::super::{probe_engine, AuthState};
    use super::*;
    use crate::engine::shared::set_engine_model_config;
    use crate::pixie_gateway::{self, test_support, StoredGatewayConfig};
    use pixie_pi::ai::types::AssistantMessage;
    use serde_json::json;
    use std::path::PathBuf;

    /// Puts everything back: no model config, no gateway key, real environment,
    /// no cached model catalog.
    struct CleanUp;
    impl Drop for CleanUp {
        fn drop(&mut self) {
            set_test_env(&[]);
            pixie_gateway::reset_for_test(None, None, None);
            set_engine_model_config("builtin", HashMap::new());
            invalidate_model_catalog();
        }
    }

    /// Take the shared model-config lock and start from "nothing configured":
    /// no custom model, an empty environment, no gateway key, no cached catalog.
    fn fresh() -> (std::sync::MutexGuard<'static, ()>, CleanUp) {
        let guard = crate::engine::shared::lock_model_configs_for_tests();
        set_engine_model_config("builtin", HashMap::new());
        set_test_env(&[]);
        pixie_gateway::reset_for_test(None, None, None);
        invalidate_model_catalog();
        (guard, CleanUp)
    }

    fn gateway_cfg(url: &str, key: &str) -> StoredGatewayConfig {
        StoredGatewayConfig {
            url: url.to_string(),
            key: key.to_string(),
            model: pixie_gateway::DEFAULT_MODEL.to_string(),
            expires_at: None,
            quota_tokens: Some(200_000),
            name: "pixie-app-test".to_string(),
        }
    }

    fn custom_config(pairs: &[(&str, &str)]) {
        set_engine_model_config(
            "builtin",
            pairs
                .iter()
                .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
                .collect(),
        );
    }

    /// Explicit user configuration so the debug-build gateway guard (which
    /// refuses renewals without one) lets the swap through — same wiring as
    /// pixie_gateway's `debug_allows_explicit_base_url_test_config`: BASE_URL
    /// points at the stand-in model endpoint, and key/model mirror the gateway
    /// state, so the post-swap `apply(resolve_config())` keeps the session on
    /// exactly the endpoint and key the assertions expect.
    fn explicit_test_config(base_url: &str, api_key: &str) {
        custom_config(&[
            ("ANTHROPIC_API_KEY", api_key),
            ("ANTHROPIC_BASE_URL", base_url),
            ("ANTHROPIC_MODEL", DEFAULT_MODEL),
        ]);
    }

    #[test]
    fn default_model_is_a_real_model_id_not_ui_placeholder() {
        assert_ne!(DEFAULT_MODEL, "builtin");
    }

    /// Priority: the user's own configuration > gateway key > not configured.
    #[test]
    fn the_gateway_only_applies_when_the_user_configured_nothing() {
        let none = |_key: &str| false;
        let model_only = |key: &str| key == "ANTHROPIC_MODEL";
        let base_url_only = |key: &str| key == "ANTHROPIC_BASE_URL";
        assert_eq!(pick_source(none, false), ModelSource::Missing);
        assert_eq!(pick_source(none, true), ModelSource::Gateway);
        // Any single custom item makes the whole set the user's.
        assert_eq!(pick_source(model_only, true), ModelSource::User);
        assert_eq!(pick_source(base_url_only, true), ModelSource::User);
        assert_eq!(pick_source(model_only, false), ModelSource::User);
    }

    #[test]
    fn gateway_config_works_and_yields_to_user_override() {
        let (_guard, _clean) = fresh();
        // Nothing configured: the original "not configured" state. The default
        // model is still reported as a placeholder, with no key to use it.
        assert_eq!(model_source(), ModelSource::Missing);
        assert!(resolve_config().api_key.is_empty());
        assert_eq!(resolve_config().base_url, None);
        assert_eq!(resolve_config().model, DEFAULT_MODEL);

        // Only a gateway key: it supplies the URL, the key and the model.
        pixie_gateway::set_current(Some(gateway_cfg(
            "https://gateway.example",
            "gw_test_unit_1234567890",
        )));
        assert_eq!(model_source(), ModelSource::Gateway);
        assert_eq!(resolve_config().api_key, "gw_test_unit_1234567890");
        assert_eq!(
            resolve_config().base_url.as_deref(),
            Some("https://gateway.example")
        );
        assert_eq!(resolve_config().model, "standard");

        // The user's own configuration wins and is never mixed with the gateway's.
        custom_config(&[
            ("ANTHROPIC_API_KEY", "sk-user"),
            ("ANTHROPIC_MODEL", "my-model"),
        ]);
        assert_eq!(model_source(), ModelSource::User);
        assert_eq!(resolve_config().api_key, "sk-user");
        // No custom base URL: not borrowed from the gateway either.
        assert_eq!(resolve_config().base_url, None);
        assert_eq!(resolve_config().model, "my-model");

        // Clearing the custom model falls back to the gateway key seamlessly.
        custom_config(&[]);
        assert_eq!(model_source(), ModelSource::Gateway);
        assert_eq!(resolve_config().api_key, "gw_test_unit_1234567890");

        // Environment variables count as the user's configuration too.
        set_test_env(&[("ANTHROPIC_MODEL", "claude-from-env")]);
        assert_eq!(model_source(), ModelSource::User);
        assert!(
            resolve_config().api_key.is_empty(),
            "a custom model name must not borrow the gateway key"
        );
        assert_eq!(resolve_config().model, "claude-from-env");
        set_test_env(&[
            ("ANTHROPIC_API_KEY", "  sk-from-env\n"),
            ("ANTHROPIC_BASE_URL", "https://proxy.example/v1/"),
        ]);
        assert_eq!(resolve_config().api_key, "sk-from-env");
        assert_eq!(resolve_config().model, DEFAULT_MODEL);
        assert_eq!(
            resolve_config().base_url.as_deref(),
            Some("https://proxy.example/v1/")
        );
    }

    /// A field that only holds whitespace is not a configuration. Before, a
    /// blank key counted as "configured" and every request failed on it.
    #[test]
    fn blank_values_do_not_count_as_a_custom_configuration() {
        let (_guard, _clean) = fresh();
        pixie_gateway::set_current(Some(gateway_cfg("https://g.example", "gw_test_blank")));
        custom_config(&[("ANTHROPIC_API_KEY", "   "), ("ANTHROPIC_BASE_URL", "\n")]);
        assert_eq!(model_source(), ModelSource::Gateway);
        assert_eq!(resolve_config().api_key, "gw_test_blank");
        // A real value is used as typed, minus surrounding whitespace.
        custom_config(&[("ANTHROPIC_API_KEY", "  sk-user  ")]);
        assert_eq!(model_source(), ModelSource::User);
        assert_eq!(resolve_config().api_key, "sk-user");
    }

    /// The engine is "ready" as soon as any key can be used — the gateway's
    /// included, so the first launch needs no manual configuration.
    #[test]
    fn only_a_gateway_key_makes_the_engine_ready() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let nothing = check_available().await;
            assert!(!nothing.available);
            assert!(
                nothing
                    .error
                    .as_deref()
                    .unwrap_or("")
                    .contains(NOT_CONFIGURED_MARKER),
                "{:?}",
                nothing.error
            );
            assert_eq!(probe_engine("builtin").await.auth_state, AuthState::Unknown);
            // Nothing configured: no catalog, nothing to pick from.
            assert!(
                list_models(false).await.is_empty(),
                "{:?}",
                list_models(false).await
            );

            pixie_gateway::set_current(Some(gateway_cfg(
                "https://g.example",
                "gw_test_ready_000000",
            )));
            assert!(check_available().await.available);
            assert!(check_available().await.error.is_none());
            let probed = probe_engine("builtin").await;
            assert!(probed.available);
            assert_eq!(probed.auth_state, AuthState::Ready);
            // The gateway supplies exactly one alias — one model is no choice.
            assert_eq!(
                list_models(false).await,
                vec![("standard".to_string(), "standard".to_string())]
            );

            // The user's own configuration wins. With a base URL nothing can
            // answer, the listing counts as failed: still no models, and the
            // failure stays between the engine and the log.
            set_test_env(&[("ANTHROPIC_BASE_URL", "http://127.0.0.1:1")]);
            custom_config(&[("ANTHROPIC_API_KEY", "sk-user")]);
            assert_eq!(probe_engine("builtin").await.auth_state, AuthState::Ready);
            assert!(list_models(false).await.is_empty());
        });
    }

    #[test]
    fn request_failures_are_classified_and_never_carry_the_key() {
        let (_guard, _clean) = fresh();
        let secret = "gw_test_secret_1234567";
        let http = ApiFailure::parse(
            r#"Anthropic API error (401 Unauthorized): {"type":"error","error":{"type":"authentication_error","message":"Invalid or disabled API key"}}"#,
            secret,
        );
        assert_eq!(http.kind, ApiFailureKind::Http);
        assert_eq!(http.status, Some(401));
        assert_eq!(http.detail.as_deref(), Some("Invalid or disabled API key"));
        assert_eq!(
            http.summary(),
            "Anthropic API error (401): Invalid or disabled API key"
        );

        // Plain-text bodies are kept as they are, on one line.
        let quota = ApiFailure::parse(
            "Anthropic API error (429 Too Many Requests): 这把钥匙的额度用完了",
            secret,
        );
        assert_eq!(quota.status, Some(429));
        assert_eq!(quota.detail.as_deref(), Some("这把钥匙的额度用完了"));
        assert!(pixie_gateway::should_renew(
            quota.status,
            quota.detail.as_deref()
        ));

        // Whatever the endpoint echoes back loses the key.
        let leaked = ApiFailure::parse(
            "Anthropic API error (403 Forbidden): key gw_test_secret_1234567 is not allowed\nline two",
            secret,
        );
        assert_eq!(
            leaked.detail.as_deref(),
            Some("key *** is not allowed line two")
        );
        assert!(!leaked.summary().contains(secret));

        let network = ApiFailure::parse(
            "Request failed: error sending request for url (https://gateway.1forgen.site/v1/messages)",
            secret,
        );
        assert_eq!(network.kind, ApiFailureKind::Network);
        assert_eq!(network.status, None);

        assert_eq!(
            ApiFailure::parse("Request failed: operation timed out", secret).kind,
            ApiFailureKind::Timeout
        );
        assert_eq!(
            ApiFailure::parse("Anthropic stream ended before message_stop", secret).kind,
            ApiFailureKind::Interrupted
        );
        // An error event inside the stream has no status code.
        let inline = ApiFailure::parse(
            r#"{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"#,
            secret,
        );
        assert_eq!(inline.kind, ApiFailureKind::Other);
        assert_eq!(inline.detail.as_deref(), Some("Overloaded"));

        // Long bodies are bounded.
        let long = ApiFailure::parse(
            &format!(
                "Anthropic API error (500 Internal Server Error): {}",
                "x".repeat(2_000)
            ),
            secret,
        );
        assert_eq!(long.detail.as_deref().map(|d| d.chars().count()), Some(300));

        // Nor does `Debug` of the resolved configuration.
        pixie_gateway::set_current(Some(gateway_cfg("https://g.example", "gw_test_debug_leak")));
        let dbg = format!("{:?}", resolve_config());
        assert!(!dbg.contains("gw_test_debug_leak"), "{dbg}");
        assert!(dbg.contains("has_api_key: true"), "{dbg}");
    }

    #[test]
    fn the_engine_level_model_is_used_unless_a_conversation_overrides_it() {
        assert_eq!(effective_model(None, "standard"), "standard");
        // The UI's placeholder and blanks mean "the default".
        assert_eq!(effective_model(Some("builtin"), "standard"), "standard");
        assert_eq!(effective_model(Some("  "), "standard"), "standard");
        assert_eq!(effective_model(Some(" claude-x "), "standard"), "claude-x");
    }

    // -----------------------------------------------------------------------
    // Whole turns against a stand-in gateway + model endpoint
    // -----------------------------------------------------------------------

    /// One reply of the local stand-in model endpoint.
    #[derive(Clone, Copy)]
    enum Reply {
        /// 200: a streamed text answer.
        Text(&'static str),
        /// 200: a streamed text answer followed by one `ls` tool call.
        ToolCall(&'static str),
        /// A reply with this status and JSON body.
        Error(u16, &'static str),
        /// 200: a text stream that delivers one delta and then never finishes —
        /// the connection stays open with no further bytes, so the turn hangs
        /// mid-stream until it is cancelled.
        Stall(&'static str),
    }

    const REJECTED: Reply = Reply::Error(
        401,
        r#"{"type":"error","error":{"type":"authentication_error","message":"Invalid or disabled API key"}}"#,
    );

    /// What the stand-in endpoint saw on one request.
    #[derive(Debug, Clone)]
    struct Seen {
        /// The `x-api-key` header the request was sent with.
        api_key: Option<String>,
        /// The model name the request asked for.
        model: Option<String>,
        /// The conversation the request carried (`messages` of the body).
        messages: Vec<serde_json::Value>,
        /// The body's `thinking` object (`Null` when the body has none).
        thinking: serde_json::Value,
        /// The body's `output_config` object (`Null` when the body has none).
        output_config: serde_json::Value,
    }

    impl Seen {
        /// Roles of the conversation carried by this request.
        fn roles(&self) -> Vec<&str> {
            self.messages
                .iter()
                .map(|m| m["role"].as_str().unwrap_or(""))
                .collect()
        }

        /// The request asks for adaptive thinking at `effort`, the way a model
        /// behind the gateway is meant to be asked.
        fn asks_adaptive(&self, effort: &str) -> bool {
            self.thinking == json!({"type":"adaptive","display":"summarized","effort":effort})
                && self.output_config == json!({ "effort": effort })
        }

        /// The request turns thinking off and sends no effort, the way the
        /// user's own endpoint is meant to be asked.
        fn asks_thinking_off(&self) -> bool {
            self.thinking == json!({ "type": "disabled" }) && self.output_config.is_null()
        }
    }

    fn sse(events: &[serde_json::Value]) -> String {
        events
            .iter()
            .map(|ev| {
                format!(
                    "event: {}\ndata: {ev}\n\n",
                    ev["type"].as_str().unwrap_or("message")
                )
            })
            .collect()
    }

    fn message_start() -> serde_json::Value {
        json!({"type":"message_start","message":{"id":"msg_fake","type":"message","role":"assistant","content":[],"usage":{"input_tokens":3,"output_tokens":1}}})
    }

    /// Anthropic Messages streaming format: start, one text block, finish.
    fn text_events(text: &str) -> Vec<serde_json::Value> {
        vec![
            message_start(),
            json!({"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}),
            json!({"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":text}}),
            json!({"type":"content_block_stop","index":0}),
            json!({"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}),
            json!({"type":"message_stop"}),
        ]
    }

    /// A text stream that delivers one delta and stops mid-message — no block
    /// stop, no message stop.
    fn stall_events(text: &str) -> Vec<serde_json::Value> {
        vec![
            message_start(),
            json!({"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}),
            json!({"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":text}}),
        ]
    }

    /// A text block, then one `ls` tool call, ending the turn with `tool_use`.
    fn tool_call_events(text: &str) -> Vec<serde_json::Value> {
        vec![
            message_start(),
            json!({"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}),
            json!({"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":text}}),
            json!({"type":"content_block_stop","index":0}),
            json!({"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_fake","name":"ls","input":{}}}),
            json!({"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{}"}}),
            json!({"type":"content_block_stop","index":1}),
            json!({"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":2}}),
            json!({"type":"message_stop"}),
        ]
    }

    /// A local stand-in for the model endpoint: listens on 127.0.0.1, answers
    /// each connection with the next item of `script`, and reports every request
    /// it saw. Returns its base URL.
    async fn scripted_model(
        script: Vec<Reply>,
    ) -> (String, tokio::sync::mpsc::UnboundedReceiver<Seen>) {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
        tokio::spawn(async move {
            for reply in script {
                let (mut socket, _) = listener.accept().await.unwrap();
                let mut raw: Vec<u8> = Vec::new();
                let mut chunk = [0u8; 4096];
                // Read up to the end of the headers, then the body by Content-Length.
                let head_end = loop {
                    if let Some(at) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                        break at + 4;
                    }
                    let n = socket.read(&mut chunk).await.unwrap();
                    assert!(n > 0, "connection closed early");
                    raw.extend_from_slice(&chunk[..n]);
                };
                let head = String::from_utf8_lossy(&raw[..head_end]).to_string();
                let len: usize = head
                    .lines()
                    .find_map(|line| {
                        line.to_ascii_lowercase()
                            .strip_prefix("content-length:")
                            .map(|value| value.trim().parse().unwrap())
                    })
                    .unwrap_or(0);
                while raw.len() < head_end + len {
                    let n = socket.read(&mut chunk).await.unwrap();
                    assert!(n > 0, "body truncated");
                    raw.extend_from_slice(&chunk[..n]);
                }
                let api_key = head
                    .lines()
                    .skip(1)
                    .filter_map(|line| line.split_once(':'))
                    .find(|(name, _)| name.eq_ignore_ascii_case("x-api-key"))
                    .map(|(_, value)| value.trim().to_string());
                let body: serde_json::Value = serde_json::from_slice(&raw[head_end..]).unwrap();
                let _ = tx.send(Seen {
                    api_key,
                    model: body["model"].as_str().map(str::to_string),
                    messages: body["messages"].as_array().cloned().unwrap_or_default(),
                    thinking: body["thinking"].clone(),
                    output_config: body["output_config"].clone(),
                });

                let response = match reply {
                    Reply::Text(text) => format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n{}",
                        sse(&text_events(text))
                    ),
                    Reply::ToolCall(text) => format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n{}",
                        sse(&tool_call_events(text))
                    ),
                    Reply::Error(status, body) => format!(
                        "HTTP/1.1 {status} Error\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    ),
                    Reply::Stall(text) => {
                        // Deliver the partial stream, then hold the connection
                        // open without sending anything more (and without the
                        // shutdown a finished reply does).
                        let response = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n{}",
                            sse(&stall_events(text))
                        );
                        let _ = socket.write_all(response.as_bytes()).await;
                        tokio::time::sleep(std::time::Duration::from_secs(60)).await;
                        continue;
                    }
                };
                let _ = socket.write_all(response.as_bytes()).await;
                let _ = socket.shutdown().await;
            }
        });
        (base, rx)
    }

    /// A session that runs on a gateway key. The key's gateway address points at
    /// the stand-in model endpoint, which answers with `script`. When
    /// `fresh_key` is given, a stand-in gateway answers one `POST /v1/keys` with
    /// it; otherwise the gateway address is a port nobody listens on, so a swap
    /// fails and the old key must stay.
    struct Rig {
        session: BuiltinSession,
        model_requests: tokio::sync::mpsc::UnboundedReceiver<Seen>,
        /// The stand-in model endpoint's base URL — where the session sends its
        /// requests (an explicit test config's BASE_URL must name it).
        model_url: String,
        dir: PathBuf,
        gateway: Option<(
            tokio::task::JoinHandle<()>,
            tokio::sync::oneshot::Receiver<String>,
        )>,
    }

    async fn on_gateway_key(script: Vec<Reply>, fresh_key: Option<&str>) -> Rig {
        let (model, model_requests) = scripted_model(script).await;
        let (gateway_base, gateway) = match fresh_key {
            Some(key) => {
                // A key is only valid on the address that issued it, so the
                // reply names the model endpoint as the key's address.
                let (base, task, request) = test_support::mock_gateway_once(
                    200,
                    &format!(r#"{{"url":"{model}","key":"{key}","quota_tokens":200000}}"#),
                )
                .await;
                (base, Some((task, request)))
            }
            None => (test_support::dead_base().await, None),
        };
        let dir = test_support::temp_dir();
        let old = gateway_cfg(&model, "gw_test_old_key_000000");
        pixie_gateway::save_to_dir(&dir, &old).unwrap();
        pixie_gateway::reset_for_test(Some(old), Some(dir.clone()), Some(vec![gateway_base]));
        let config = resolve_config();
        assert_eq!(config.source, ModelSource::Gateway);
        let session = BuiltinSession::new(None, None, &dir.to_string_lossy(), &config);
        Rig {
            session,
            model_requests,
            model_url: model,
            dir,
            gateway,
        }
    }

    impl Rig {
        /// Run one turn; returns what the caller of `run_turn` gets, the events
        /// it emitted and the text that was streamed to the UI.
        async fn turn(&mut self) -> (String, bool, Vec<NormalizedEvent>, String) {
            let mut events = Vec::new();
            let streamed = std::sync::Arc::new(std::sync::Mutex::new(String::new()));
            let sink = streamed.clone();
            let (final_text, had_error) = self
                .session
                .run_turn("hello", &[], |evt| {
                    if let NormalizedEvent::TextDelta {
                        text: delta,
                        event_type,
                    } = &evt
                    {
                        // Only what streams in live counts: the "final" event
                        // repeats the whole message (existing behaviour).
                        if *event_type == "delta" {
                            sink.lock().unwrap().push_str(delta);
                        }
                    }
                    events.push(evt);
                })
                .await
                .unwrap();
            let streamed = streamed.lock().unwrap().clone();
            (final_text, had_error, events, streamed)
        }

        fn next_request(&mut self) -> Seen {
            self.model_requests
                .try_recv()
                .expect("the turn sent this model request")
        }

        /// Whether the stand-in gateway has already served its one key request.
        /// Takes the request, so use either this or `gateway_request`.
        fn gateway_was_asked(&mut self) -> bool {
            match &mut self.gateway {
                Some((_, request)) => request.try_recv().is_ok(),
                None => false,
            }
        }

        /// The raw request the stand-in gateway received. The turn is over, so
        /// the gateway has answered if it was asked at all; the wait only turns
        /// "never asked" into a failure instead of a hang.
        async fn gateway_request(&mut self) -> String {
            let (task, request) = self
                .gateway
                .take()
                .expect("this rig has a stand-in gateway");
            let raw = tokio::time::timeout(std::time::Duration::from_secs(5), request)
                .await
                .expect("the gateway was not asked")
                .unwrap();
            task.await.unwrap();
            raw
        }

        fn transcript(&self) -> &[Message] {
            &self.session.session.messages
        }

        fn cleanup(self) {
            let _ = std::fs::remove_dir_all(&self.dir);
        }
    }

    /// What `send_message` does for a turn: apply the configuration in effect
    /// now, then run.
    async fn refreshed_turn(session: &mut BuiltinSession, model: Option<&str>) -> (String, bool) {
        session.refresh_config(model);
        session.run_turn("hello", &[], |_| {}).await.unwrap()
    }

    fn api_error_of(events: &[NormalizedEvent]) -> Option<(&ApiFailure, &Option<String>)> {
        events.iter().find_map(|evt| match evt {
            NormalizedEvent::ApiError {
                failure,
                renew_error,
            } => Some((failure, renew_error)),
            _ => None,
        })
    }

    fn is_final(events: &[NormalizedEvent]) -> bool {
        events
            .iter()
            .any(|evt| matches!(evt, NormalizedEvent::Final { .. }))
    }

    /// The gateway rejected the key (401): swap it once and retry, so the user
    /// sees an ordinary answer instead of an error.
    #[test]
    fn a_rejected_gateway_key_is_swapped_once_and_the_request_retried() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(
                vec![REJECTED, Reply::Text("all good")],
                Some("gw_test_fresh_key_111111"),
            )
            .await;
            explicit_test_config(&rig.model_url, "gw_test_fresh_key_111111");
            let (final_text, had_error, events, streamed) = rig.turn().await;
            assert_eq!(final_text, "all good");
            assert!(!had_error);
            assert_eq!(streamed, "all good");
            assert!(is_final(&events), "the turn finished normally");
            assert!(api_error_of(&events).is_none(), "no error reached the UI");
            assert!(rig.session.last_error().is_none());

            // The failed request went out with the old key, the retry with the fresh
            // one — and those were the only two requests: one retry, no loop.
            let first = rig.next_request();
            let second = rig.next_request();
            assert_eq!(first.api_key.as_deref(), Some("gw_test_old_key_000000"));
            assert_eq!(second.api_key.as_deref(), Some("gw_test_fresh_key_111111"));
            assert!(
                rig.model_requests.try_recv().is_err(),
                "more than two model requests"
            );
            // The prompt was sent exactly once.
            assert_eq!(first.roles(), ["user"]);
            assert_eq!(second.roles(), ["user"]);

            // The fresh key is the one in use now, in memory and on disk.
            let stored = pixie_gateway::current().unwrap();
            assert_eq!(stored.key, "gw_test_fresh_key_111111");
            assert_eq!(stored.name, "pixie-app-test");
            assert_eq!(rig.session.config.api_key, stored.key);
            assert_eq!(pixie_gateway::load_from_dir(&rig.dir).unwrap(), stored);

            // One key request, to the gateway this key belongs to, keeping the device name.
            let request = rig.gateway_request().await;
            assert!(request.starts_with("POST /v1/keys HTTP/1.1"), "{request}");
            assert!(request.contains("\"name\":\"pixie-app-test\""), "{request}");
            rig.cleanup();
        });
    }

    /// Only "out of quota" (a 429 that mentions the quota) swaps the key. Plain
    /// rate limiting is not the key's fault, and a new key would not help.
    #[test]
    fn an_exhausted_gateway_key_is_swapped_but_plain_rate_limiting_is_not() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {

            let mut rig = on_gateway_key(
                vec![Reply::Error(
                    429,
                    r#"{"type":"error","error":{"type":"rate_limit_error","message":"rate limit exceeded, try again"}}"#,
                )],
                Some("gw_test_never_used"),
            )
            .await;
            let (final_text, had_error, events, streamed) = rig.turn().await;
            assert!(had_error);
            assert!(final_text.is_empty() && streamed.is_empty());
            assert!(!is_final(&events));
            let (failure, renew_error) = api_error_of(&events).expect("the failure is reported");
            assert_eq!(failure.kind, ApiFailureKind::Http);
            assert_eq!(failure.status, Some(429));
            assert_eq!(failure.detail.as_deref(), Some("rate limit exceeded, try again"));
            assert!(renew_error.is_none(), "no swap was attempted");
            assert_eq!(
                rig.next_request().api_key.as_deref(),
                Some("gw_test_old_key_000000")
            );
            assert!(rig.model_requests.try_recv().is_err(), "the request was not retried");
            assert_eq!(pixie_gateway::current().unwrap().key, "gw_test_old_key_000000");
            assert_eq!(
                rig.session.last_error(),
                Some("Anthropic API error (429): rate limit exceeded, try again")
            );
            // The stand-in gateway would have handed out a key, but it was never asked.
            assert!(!rig.gateway_was_asked(), "a rate limit is not a key problem");
            rig.cleanup();

            let mut rig = on_gateway_key(
                vec![
                    Reply::Error(
                        429,
                        r#"{"type":"error","error":{"type":"rate_limit_error","message":"这把钥匙的额度用完了"}}"#,
                    ),
                    Reply::Text("fresh quota"),
                ],
                Some("gw_test_fresh_key_222222"),
            )
            .await;
            explicit_test_config(&rig.model_url, "gw_test_fresh_key_222222");
            let (final_text, had_error, events, _) = rig.turn().await;
            assert_eq!(final_text, "fresh quota");
            assert!(!had_error);
            assert!(api_error_of(&events).is_none());
            assert_eq!(
                rig.next_request().api_key.as_deref(),
                Some("gw_test_old_key_000000")
            );
            assert_eq!(
                rig.next_request().api_key.as_deref(),
                Some("gw_test_fresh_key_222222")
            );
            assert!(rig.gateway_was_asked());
            rig.cleanup();

        });
    }

    /// When the swap fails (e.g. the daily key allowance is used up) the old key
    /// is kept, nothing is retried, and the user learns both halves.
    #[test]
    fn a_failed_swap_keeps_the_old_key_and_reports_why() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![REJECTED, Reply::Text("never reached")], None).await;
            // The swap will fail, but the guard must still let it try.
            explicit_test_config(&rig.model_url, "gw_test_old_key_000000");
            let (final_text, had_error, events, _) = rig.turn().await;

            assert!(had_error);
            assert!(final_text.is_empty());
            let (failure, renew_error) = api_error_of(&events).expect("the failure is reported");
            assert_eq!(failure.status, Some(401));
            assert_eq!(
                failure.detail.as_deref(),
                Some("Invalid or disabled API key")
            );
            // The swap's own reason travels along...
            assert!(
                renew_error
                    .as_deref()
                    .unwrap_or("")
                    .contains("Cannot reach"),
                "{renew_error:?}"
            );
            // ...and is also what the gateway status shows, next to the kept key.
            let status = pixie_gateway::build_status();
            assert!(status.has_key);
            assert_eq!(
                status.key_mask.as_deref(),
                Some(mask_key("gw_test_old_key_000000").as_str())
            );
            assert_eq!(
                status.error_code,
                Some(pixie_gateway::GatewayErrorCode::Unreachable)
            );

            assert_eq!(
                rig.next_request().api_key.as_deref(),
                Some("gw_test_old_key_000000")
            );
            assert!(
                rig.model_requests.try_recv().is_err(),
                "the request was not retried"
            );
            assert_eq!(
                pixie_gateway::current().unwrap().key,
                "gw_test_old_key_000000"
            );
            assert_eq!(
                pixie_gateway::load_from_dir(&rig.dir).unwrap().key,
                "gw_test_old_key_000000"
            );
            rig.cleanup();
        });
    }

    /// The user's own key is theirs to fix: a 401 on it is reported, never swapped.
    #[test]
    fn a_custom_key_is_never_swapped() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let (model, mut model_requests) = scripted_model(vec![REJECTED]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user-own-key"),
                ("ANTHROPIC_BASE_URL", &model),
                ("ANTHROPIC_MODEL", "my-model"),
            ]);
            let dir = test_support::temp_dir();
            let mut session =
                BuiltinSession::new(None, None, &dir.to_string_lossy(), &resolve_config());
            let mut events = Vec::new();
            let (_, had_error) = session
                .run_turn("hello", &[], |evt| events.push(evt))
                .await
                .unwrap();

            assert!(had_error);
            let (failure, renew_error) = api_error_of(&events).expect("the failure is reported");
            assert_eq!(failure.status, Some(401));
            assert!(renew_error.is_none());
            let request = model_requests.try_recv().unwrap();
            assert_eq!(request.api_key.as_deref(), Some("sk-user-own-key"));
            assert_eq!(request.model.as_deref(), Some("my-model"));
            assert!(
                pixie_gateway::current().is_none(),
                "no gateway key was ever claimed"
            );
            let _ = std::fs::remove_dir_all(&dir);
        });
    }

    /// The swap happens where the turn broke off: what the turn produced before
    /// the failure is kept, the prompt is not sent twice and the answer is not
    /// restarted from scratch.
    #[test]
    fn a_retry_continues_the_turn_instead_of_restarting_it() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(
                vec![
                    Reply::ToolCall("Let me look."),
                    REJECTED,
                    Reply::Text("All done."),
                ],
                Some("gw_test_fresh_key_333333"),
            )
            .await;
            explicit_test_config(&rig.model_url, "gw_test_fresh_key_333333");
            let (final_text, had_error, events, streamed) = rig.turn().await;

            assert!(!had_error);
            assert_eq!(final_text, "All done.");
            // Text streamed before the failure is shown once, not again.
            assert_eq!(streamed, "Let me look.All done.");
            assert!(api_error_of(&events).is_none());

            let first = rig.next_request();
            let failed = rig.next_request();
            let retried = rig.next_request();
            assert!(
                rig.model_requests.try_recv().is_err(),
                "exactly three model requests"
            );

            // Same key for both requests before the swap, the fresh one after.
            assert_eq!(first.api_key, failed.api_key);
            assert_eq!(retried.api_key.as_deref(), Some("gw_test_fresh_key_333333"));

            // The failed request and the retry carry the same conversation: prompt,
            // the tool call and its result — no second prompt, no empty assistant turn.
            assert_eq!(first.roles(), ["user"]);
            assert_eq!(failed.roles(), ["user", "assistant", "user"]);
            assert_eq!(retried.roles(), ["user", "assistant", "user"]);
            assert_eq!(failed.messages, retried.messages);
            assert_eq!(
                retried.messages[1]["content"][0]["text"],
                json!("Let me look.")
            );
            assert_eq!(retried.messages[1]["content"][1]["type"], json!("tool_use"));
            assert_eq!(
                retried.messages[2]["content"][0]["type"],
                json!("tool_result")
            );
            rig.cleanup();
        });
    }

    /// A turn that stays failed must not leave an unanswered prompt or an empty
    /// assistant turn in the transcript, and the next turn still works.
    #[test]
    fn a_failed_turn_leaves_no_unanswered_prompt_behind() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(
                vec![
                    Reply::Error(
                        500,
                        r#"{"type":"error","error":{"type":"api_error","message":"upstream is down"}}"#,
                    ),
                    Reply::Text("second turn"),
                ],
                None,
            )
            .await;
            let (_, had_error, events, _) = rig.turn().await;
            assert!(had_error);
            assert!(!is_final(&events));
            let (failure, renew_error) = api_error_of(&events).expect("the failure is reported");
            // A 5xx is not the key's fault: no swap, no retry.
            assert_eq!(failure.status, Some(500));
            assert_eq!(failure.detail.as_deref(), Some("upstream is down"));
            assert!(renew_error.is_none());
            assert!(rig.transcript().is_empty(), "{:?}", rig.transcript());
            assert!(!rig.gateway_was_asked(), "a 5xx is not a key problem");

            // The next turn starts from the real history, not from the failed prompt.
            let (final_text, had_error, _, _) = rig.turn().await;
            assert_eq!(final_text, "second turn");
            assert!(!had_error);
            rig.next_request();
            assert_eq!(rig.next_request().roles(), ["user"]);
            assert_eq!(rig.transcript().len(), 2);
            rig.cleanup();

        });
    }

    /// Switching between custom and automatic (or another session renewing the
    /// key) applies to an existing conversation on its next turn.
    #[test]
    fn an_existing_session_picks_up_a_changed_configuration() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let (model, mut model_requests) = scripted_model(vec![
                Reply::Text("custom"),
                Reply::Text("gateway"),
                Reply::Text("default"),
                Reply::Text("other model"),
                Reply::Text("custom again"),
            ])
            .await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user"),
                ("ANTHROPIC_BASE_URL", &model),
            ]);
            let dir = test_support::temp_dir();
            let mut session =
                BuiltinSession::new(None, None, &dir.to_string_lossy(), &resolve_config());

            session.refresh_config(None);
            assert_eq!(session.config.source, ModelSource::User);
            assert_eq!(refreshed_turn(&mut session, None).await.0, "custom");
            let request = model_requests.try_recv().unwrap();
            assert_eq!(request.api_key.as_deref(), Some("sk-user"));
            assert_eq!(request.model.as_deref(), Some(DEFAULT_MODEL));
            // The user's own endpoint: thinking off, no effort fields.
            assert!(request.asks_thinking_off(), "{:?}", request);

            // The user clears the custom model: back to the gateway key, same transcript.
            pixie_gateway::set_current(Some(gateway_cfg(&model, "gw_test_after_custom")));
            custom_config(&[]);
            assert_eq!(refreshed_turn(&mut session, None).await.0, "gateway");
            let request = model_requests.try_recv().unwrap();
            assert_eq!(request.api_key.as_deref(), Some("gw_test_after_custom"));
            assert_eq!(request.model.as_deref(), Some("standard"));
            // The transcript survived the switch.
            assert_eq!(request.roles(), ["user", "assistant", "user"]);
            // The thinking setting switched with the source.
            assert!(request.asks_adaptive("low"), "{:?}", request);
            assert_eq!(session.session.thinking, ThinkingLevel::Low);
            assert!(session.session.model.force_adaptive_thinking);

            // A per-conversation model override is applied on top.
            assert_eq!(
                refreshed_turn(&mut session, Some("builtin")).await.0,
                "default"
            );
            assert_eq!(
                model_requests.try_recv().unwrap().model.as_deref(),
                Some("standard")
            );
            assert_eq!(
                refreshed_turn(&mut session, Some("other-model")).await.0,
                "other model"
            );
            let request = model_requests.try_recv().unwrap();
            assert_eq!(request.model.as_deref(), Some("other-model"));
            assert!(request.asks_adaptive("low"), "{:?}", request);

            // Back to the user's own endpoint: thinking off again, same transcript.
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user"),
                ("ANTHROPIC_BASE_URL", &model),
            ]);
            assert_eq!(refreshed_turn(&mut session, None).await.0, "custom again");
            let request = model_requests.try_recv().unwrap();
            // Four turns of history, then the new prompt.
            assert_eq!(request.roles().len(), 9);
            assert!(request.asks_thinking_off(), "{:?}", request);
            assert_eq!(session.session.thinking, ThinkingLevel::Off);
            assert!(!session.session.model.force_adaptive_thinking);
            let _ = std::fs::remove_dir_all(&dir);
        });
    }

    /// A model behind the gateway may refuse to run with thinking off (MiniMax-M4
    /// answers 400 "requires adaptive thinking"), so a gateway session asks for
    /// adaptive thinking at the low effort — on the wire and in the session.
    #[test]
    fn a_gateway_session_asks_for_adaptive_thinking_at_low_effort() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text("好")], None).await;
            assert_eq!(rig.session.session.thinking, ThinkingLevel::Low);
            assert!(rig.session.session.model.force_adaptive_thinking);
            assert_eq!(refreshed_turn(&mut rig.session, None).await.0, "好");
            let request = rig.next_request();
            assert!(
                request.asks_adaptive("low"),
                "thinking={}, output_config={}",
                request.thinking,
                request.output_config
            );
            // Still so once the configuration was applied afresh.
            assert_eq!(rig.session.session.thinking, ThinkingLevel::Low);
            assert!(rig.session.session.model.force_adaptive_thinking);
            rig.cleanup();
        });
    }

    /// The user's own endpoint is asked as before: thinking off, no effort
    /// fields it may not know.
    #[test]
    fn a_custom_session_keeps_thinking_off() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let (model, mut model_requests) = scripted_model(vec![Reply::Text("custom")]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user-own-key"),
                ("ANTHROPIC_BASE_URL", &model),
            ]);
            let dir = test_support::temp_dir();
            let config = resolve_config();
            assert_eq!(config.source, ModelSource::User);
            let mut session = BuiltinSession::new(None, None, &dir.to_string_lossy(), &config);
            assert_eq!(session.session.thinking, ThinkingLevel::Off);
            assert!(!session.session.model.force_adaptive_thinking);
            assert_eq!(refreshed_turn(&mut session, None).await.0, "custom");
            let request = model_requests.try_recv().unwrap();
            assert!(
                request.asks_thinking_off(),
                "thinking={}, output_config={}",
                request.thinking,
                request.output_config
            );
            assert_eq!(session.session.thinking, ThinkingLevel::Off);
            assert!(!session.session.model.force_adaptive_thinking);
            let _ = std::fs::remove_dir_all(&dir);
        });
    }

    /// The thinking setting follows the model source, nothing else.
    #[test]
    fn thinking_follows_the_model_source() {
        let off = ThinkingMode {
            level: ThinkingLevel::Off,
            force_adaptive: false,
        };
        assert_eq!(ModelSource::Missing.thinking(), off);
        assert_eq!(ModelSource::User.thinking(), off);
        assert_eq!(
            ModelSource::Gateway.thinking(),
            ThinkingMode {
                level: ThinkingLevel::Low,
                force_adaptive: true,
            }
        );
    }

    // -----------------------------------------------------------------------
    // The model catalog (story E): per source, deduped, cached, fail-closed
    // -----------------------------------------------------------------------

    /// A stand-in for the user's own endpoint: answers `GET /v1/models` with
    /// the next scripted body (a `!<status>` prefix sends that status with an
    /// empty JSON object) and counts the requests it saw. A scripted `None`
    /// holds the connection without answering, so the client hits its timeout.
    async fn catalog_server(
        script: Vec<Option<&'static str>>,
    ) -> (String, std::sync::Arc<std::sync::atomic::AtomicUsize>) {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let hits = std::sync::Arc::new(AtomicUsize::new(0));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let hits_for_task = hits.clone();
        tokio::spawn(async move {
            for reply in script {
                let (mut socket, _) = listener.accept().await.unwrap();
                hits_for_task.fetch_add(1, Ordering::SeqCst);
                // Drain the request (a GET is headers only) so it can be sent.
                let mut chunk = [0u8; 4096];
                loop {
                    let n = socket.read(&mut chunk).await.unwrap();
                    if n == 0 || chunk[..n].windows(4).any(|w| w == b"\r\n\r\n") {
                        break;
                    }
                }
                let response = match reply {
                    None => {
                        // Keep the socket open without answering: the client
                        // must run into its timeout, not see a closed socket.
                        let _ = tokio::time::sleep(std::time::Duration::from_secs(10)).await;
                        continue;
                    }
                    Some(status_body) => match status_body.strip_prefix('!') {
                        Some(status) => format!(
                            "HTTP/1.1 {status} No\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
                        ),
                        None => format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n{status_body}"
                        ),
                    },
                };
                let _ = socket.write_all(response.as_bytes()).await;
                let _ = socket.shutdown().await;
            }
            // Script done: the listener drops, any further request is refused.
        });
        (base, hits)
    }

    fn runtime() -> tokio::runtime::Runtime {
        tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap()
    }

    /// Nothing configured: no models at all. An empty catalog is what keeps
    /// the picker hidden — and it is today's default view (E1).
    #[test]
    fn nothing_configured_lists_no_models() {
        let (_guard, _clean) = fresh();
        runtime().block_on(async {
            assert!(list_models(false).await.is_empty());
        });
    }

    /// A gateway key carries one model alias: that alias is the whole catalog
    /// (a real gateway directory would be a cross-repo contract change). One
    /// model still means "no choice" for the picker.
    #[test]
    fn a_gateway_key_lists_its_single_alias() {
        let (_guard, _clean) = fresh();
        runtime().block_on(async {
            let mut cfg = gateway_cfg("https://gateway.example", "gw_test_alias_000000");
            cfg.model = "mini-max-m4".to_string();
            pixie_gateway::set_current(Some(cfg));
            assert_eq!(
                list_models(false).await,
                vec![("mini-max-m4".to_string(), "mini-max-m4".to_string())]
            );
        });
    }

    /// The user's own endpoint: ids come from `data[].id`, are deduped (first
    /// occurrence wins), and the listing is cached — the same configuration is
    /// served from the cache within the TTL, a save (invalidate) fetches
    /// afresh.
    #[test]
    fn the_user_catalog_is_deduped_cached_and_invalidated_by_a_save() {
        let (_guard, _clean) = fresh();
        runtime().block_on(async {
            use std::sync::atomic::Ordering;
            let body = r#"{"data":[{"id":"model-b"},{"id":"model-a"},{"id":"model-b"},{"id":"model-c"},{"id":"  "}]}"#;
            let (base, hits) = catalog_server(vec![Some(body), Some(body)]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user-catalog"),
                ("ANTHROPIC_BASE_URL", &base),
            ]);
            let models = list_models(false).await;
            assert_eq!(
                models,
                vec![
                    ("model-b".to_string(), "model-b".to_string()),
                    ("model-a".to_string(), "model-a".to_string()),
                    ("model-c".to_string(), "model-c".to_string()),
                ],
                "deduped, order kept, blanks dropped"
            );
            assert_eq!(hits.load(Ordering::SeqCst), 1);

            // Within the TTL the cache serves the catalog: no new request.
            assert_eq!(list_models(false).await, models);
            assert_eq!(hits.load(Ordering::SeqCst), 1);

            // A Settings save invalidates the cache: the next ask refetches.
            invalidate_model_catalog();
            assert_eq!(list_models(false).await, models);
            assert_eq!(hits.load(Ordering::SeqCst), 2);
        });
    }

    /// Past the TTL the cached catalog is stale: the next ask fetches afresh.
    #[test]
    fn the_cached_catalog_expires_after_the_ttl() {
        let (_guard, _clean) = fresh();
        runtime().block_on(async {
            use std::sync::atomic::Ordering;
            let body = r#"{"data":[{"id":"m-one"},{"id":"m-two"}]}"#;
            let (base, hits) = catalog_server(vec![Some(body), Some(body)]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user-ttl"),
                ("ANTHROPIC_BASE_URL", &base),
            ]);
            assert_eq!(list_models(false).await.len(), 2);
            assert_eq!(list_models(false).await.len(), 2, "still cached");
            assert_eq!(hits.load(Ordering::SeqCst), 1);

            tokio::time::sleep(CATALOG_TTL + std::time::Duration::from_millis(150)).await;
            assert_eq!(list_models(false).await.len(), 2, "stale: refetched");
            assert_eq!(hits.load(Ordering::SeqCst), 2);
        });
    }

    /// The cache is keyed by the configuration (source, base URL, key): a
    /// catalog fetched for one endpoint must never be served for another.
    #[test]
    fn the_catalog_cache_is_keyed_by_the_configuration() {
        let (_guard, _clean) = fresh();
        runtime().block_on(async {
            use std::sync::atomic::Ordering;
            let body = r#"{"data":[{"id":"m-x"}]}"#;
            let (base, hits) = catalog_server(vec![Some(body), Some(body), Some(body)]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-key-one"),
                ("ANTHROPIC_BASE_URL", &base),
            ]);
            assert_eq!(list_models(false).await.len(), 1);
            assert_eq!(hits.load(Ordering::SeqCst), 1);

            // Another key, same endpoint: a different catalog key — refetch.
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-key-two"),
                ("ANTHROPIC_BASE_URL", &base),
            ]);
            assert_eq!(list_models(false).await.len(), 1);
            assert_eq!(hits.load(Ordering::SeqCst), 2);

            // Another base URL string (even one normalizing to the same
            // address): refetch.
            let slashed = format!("{base}/");
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-key-two"),
                ("ANTHROPIC_BASE_URL", &slashed),
            ]);
            assert_eq!(list_models(false).await.len(), 1);
            assert_eq!(hits.load(Ordering::SeqCst), 3);
        });
    }

    /// Fail-closed: 404, a non-JSON body, a JSON body without a `data` array,
    /// and a stalled request (timeout) all count as "no models" — the picker
    /// hides, nothing errors out, and the failure is not cached either (the
    /// next trigger may try again).
    #[test]
    fn a_failed_catalog_counts_as_no_models() {
        let (_guard, _clean) = fresh();
        runtime().block_on(async {
            use std::sync::atomic::Ordering;

            // Upstream does not implement listing (404) — and the empty
            // result is not cached: a later trigger asks again.
            let (base, hits) = catalog_server(vec![Some("!404"), Some("!404")]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user-e2b"),
                ("ANTHROPIC_BASE_URL", &base),
            ]);
            assert!(list_models(false).await.is_empty());
            assert!(list_models(false).await.is_empty());
            assert_eq!(hits.load(Ordering::SeqCst), 2);

            // Not JSON.
            let (base, _) = catalog_server(vec![Some("hello, not json")]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user-e2b"),
                ("ANTHROPIC_BASE_URL", &base),
            ]);
            assert!(list_models(false).await.is_empty());

            // JSON, but no model list in it.
            let (base, _) = catalog_server(vec![Some(r#"{"object":"list"}"#)]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user-e2b"),
                ("ANTHROPIC_BASE_URL", &base),
            ]);
            assert!(list_models(false).await.is_empty());

            // The endpoint accepts the connection but never answers: the
            // request gives up after CATALOG_TIMEOUT, still without an error.
            let (base, _) = catalog_server(vec![None]).await;
            custom_config(&[
                ("ANTHROPIC_API_KEY", "sk-user-e2b"),
                ("ANTHROPIC_BASE_URL", &base),
            ]);
            let started = std::time::Instant::now();
            assert!(list_models(false).await.is_empty());
            assert!(
                started.elapsed() < std::time::Duration::from_secs(3),
                "the timeout, not the 10 s stall, ended the request"
            );
        });
    }
    // -----------------------------------------------------------------------
    // Stop must really stop (defect 2): cancellation mid-stream
    // -----------------------------------------------------------------------

    /// A `tool_use` content block for transcript-tail tests.
    fn tool_call(id: &str) -> ContentBlock {
        ContentBlock::ToolCall {
            id: id.to_string(),
            name: "ls".to_string(),
            arguments: serde_json::json!({}),
        }
    }

    /// The tool result answering [`tool_call`].
    fn tool_result(id: &str) -> Message {
        Message::ToolResult(pixie_pi::ai::types::ToolResultMessage {
            tool_call_id: id.to_string(),
            tool_name: "ls".to_string(),
            content: Vec::new(),
            is_error: false,
            timestamp: 0,
        })
    }

    /// Cancelling a running turn ends it promptly: what streamed stays as the
    /// answer, the turn reports a normal (non-error) completion, and the
    /// transcript is left in a shape the next turn can serialize.
    #[test]
    fn cancelling_mid_stream_stops_promptly_and_keeps_the_partial_text() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Stall("partial an")], None).await;
            let token = CancellationToken::new();

            let streamed = std::sync::Arc::new(std::sync::Mutex::new(String::new()));
            let sink = streamed.clone();
            let mut events = Vec::new();

            // The future borrows the session, so it lives in this block and is
            // gone before the transcript is read below.
            let (final_text, had_error, cancel_lag) = {
                let mut turn = std::pin::pin!(rig.session.run_turn_with_cancel_token(
                    "hello",
                    &[],
                    token.clone(),
                    |evt| {
                        if let NormalizedEvent::TextDelta {
                            text: delta,
                            event_type,
                        } = &evt
                        {
                            if *event_type == "delta" {
                                sink.lock().unwrap().push_str(delta);
                            }
                        }
                        events.push(evt);
                    }
                ));

                // Cancel as soon as the first delta has streamed — the turn is
                // then parked on the SSE read, mid-message.
                let cancel_once = async {
                    loop {
                        if !streamed.lock().unwrap().is_empty() {
                            break;
                        }
                        tokio::task::yield_now().await;
                    }
                    let started = std::time::Instant::now();
                    token.cancel();
                    started
                };

                // Without a working cancel the turn never ends and this times
                // out.
                let (turn_result, cancel_at) = tokio::join!(
                    tokio::time::timeout(std::time::Duration::from_secs(10), &mut turn),
                    cancel_once
                );
                let Ok(Ok((final_text, had_error))) = turn_result else {
                    panic!("turn did not end after cancel");
                };
                (final_text, had_error, cancel_at.elapsed())
            };

            assert!(
                cancel_lag < std::time::Duration::from_secs(5),
                "cancel returned promptly"
            );

            // Manual stop = normal completion (PO 口径 §6): partial text kept,
            // no error flagged, the ordinary Final event emitted, no ApiError.
            assert_eq!(streamed.lock().unwrap().as_str(), "partial an");
            assert_eq!(final_text, "partial an");
            assert!(!had_error);
            assert!(is_final(&events), "the stopped turn finished normally");
            assert!(api_error_of(&events).is_none(), "no error reached the UI");

            // The transcript keeps the partial reply as the turn's answer, in
            // a shape the next request can serialize.
            let transcript = rig.transcript();
            assert_eq!(transcript.len(), 2, "prompt + the partial reply");
            assert!(matches!(transcript[0], Message::User(_)));
            let Message::Assistant(a) = &transcript[1] else {
                panic!("expected the partial reply as assistant message");
            };
            assert_eq!(a.text_content(), "partial an");
            assert_ne!(a.stop_reason, StopReason::Error);

            rig.cleanup();
        });
    }

    /// Cancelled rounds repair the transcript tail — unit level.
    #[test]
    fn aborted_tail_repair_keeps_answered_tools_and_drops_dangling_ones() {
        let (_guard, _clean) = fresh();
        let mut session = BuiltinSession::new(None, None, ".", &resolve_config());
        session.session.messages = vec![
            Message::User(UserMessage::text("hello")),
            Message::Assistant(AssistantMessage {
                content: vec![
                    ContentBlock::Text {
                        text: "checking".into(),
                    },
                    tool_call("toolu_1"),
                    tool_call("toolu_2"),
                ],
                ..AssistantMessage::empty()
            }),
            tool_result("toolu_1"),
        ];
        session.repair_aborted_tail("");
        assert_eq!(session.session.messages.len(), 3);
        let Message::Assistant(a) = &session.session.messages[1] else {
            panic!("assistant message must stay");
        };
        assert_eq!(a.content.len(), 2, "text + the answered tool call only");
        assert!(matches!(&a.content[1], ContentBlock::ToolCall { id, .. } if id == "toolu_1"));
        assert!(matches!(
            session.session.messages[2],
            Message::ToolResult(_)
        ));
    }

    #[test]
    fn aborted_tail_repair_restores_the_partial_text() {
        let (_guard, _clean) = fresh();
        let mut session = BuiltinSession::new(None, None, ".", &resolve_config());
        session.session.messages = vec![
            Message::User(UserMessage::text("hello")),
            // pixie-pi replaces the slot with an empty terminal message on abort.
            Message::Assistant(AssistantMessage::empty()),
        ];
        session.repair_aborted_tail("partial an");
        assert_eq!(session.session.messages.len(), 2);
        let Message::Assistant(a) = &session.session.messages[1] else {
            panic!("expected assistant message");
        };
        assert_eq!(a.text_content(), "partial an");
        assert_ne!(a.stop_reason, StopReason::Error);
    }

    #[test]
    fn aborted_tail_repair_leaves_a_finished_turn_untouched() {
        // A cancel that raced in after the turn had already completed must not
        // rewrite the completed reply.
        let (_guard, _clean) = fresh();
        let mut session = BuiltinSession::new(None, None, ".", &resolve_config());
        session.session.messages = vec![
            Message::User(UserMessage::text("hello")),
            Message::Assistant(AssistantMessage {
                content: vec![ContentBlock::Text {
                    text: "all done".into(),
                }],
                ..AssistantMessage::empty()
            }),
        ];
        session.repair_aborted_tail("all done");
        assert_eq!(session.session.messages.len(), 2);
        let Message::Assistant(a) = &session.session.messages[1] else {
            panic!("expected assistant message");
        };
        assert_eq!(a.text_content(), "all done");
    }

    // -----------------------------------------------------------------------
    // B2 一键继续: resuming an interrupted or failed turn
    // -----------------------------------------------------------------------

    /// One finished tool step as the UI reports it for a continue.
    fn continued(id: &str, input: &str, result: &str, is_error: bool) -> ContinuedTool {
        ContinuedTool {
            id: id.to_string(),
            name: "ls".to_string(),
            input: Some(input.to_string()),
            result: Some(result.to_string()),
            is_error,
        }
    }

    /// The transcript an interrupted turn leaves behind: prompt, one assistant
    /// with `ids` tool calls, the answer for every id in `answered`, then the
    /// text that streamed before the break.
    fn interrupted_transcript(ids: &[&str], answered: &[&str], partial: &str) -> Vec<Message> {
        let mut messages = vec![Message::User(UserMessage::text("hello"))];
        if !ids.is_empty() {
            messages.push(Message::Assistant(AssistantMessage {
                content: ids.iter().map(|id| tool_call(id)).collect(),
                ..AssistantMessage::empty()
            }));
            for id in answered {
                messages.push(tool_result(id));
            }
        }
        messages.push(Message::Assistant(AssistantMessage {
            content: vec![ContentBlock::Text {
                text: partial.to_string(),
            }],
            ..AssistantMessage::empty()
        }));
        messages
    }

    fn roles(messages: &[serde_json::Value]) -> Vec<&str> {
        messages
            .iter()
            .map(|m| m["role"].as_str().unwrap_or("?"))
            .collect()
    }

    /// The transcript text of a serialized request message — a text-only user
    /// turn serializes as a plain string, the rest as content blocks.
    fn request_text(message: &serde_json::Value) -> String {
        match &message["content"] {
            serde_json::Value::String(text) => text.clone(),
            serde_json::Value::Array(blocks) => blocks
                .iter()
                .filter_map(|b| b["text"].as_str())
                .collect::<Vec<_>>()
                .join(""),
            _ => String::new(),
        }
    }

    impl Rig {
        /// Run the resume; returns what `run_turn_continue` returns, the events
        /// it emitted and the text that streamed to the UI. `history` is the
        /// UI-reported conversation history (story S) — empty by default.
        async fn continue_turn(
            &mut self,
            prompt: &str,
            prefix: &str,
            tools: &[ContinuedTool],
            history: &[HistoryMessage],
        ) -> (String, bool, Vec<NormalizedEvent>, String) {
            let mut events = Vec::new();
            let streamed = std::sync::Arc::new(std::sync::Mutex::new(String::new()));
            let sink = streamed.clone();
            let (final_text, had_error) = self
                .session
                .run_turn_continue(
                    prompt,
                    prefix,
                    tools,
                    history,
                    CancellationToken::new(),
                    |evt| {
                        if let NormalizedEvent::TextDelta {
                            text: delta,
                            event_type,
                        } = &evt
                        {
                            if *event_type == "delta" {
                                sink.lock().unwrap().push_str(delta);
                            }
                        }
                        events.push(evt);
                    },
                )
                .await
                .unwrap();
            let streamed = streamed.lock().unwrap().clone();
            (final_text, had_error, events, streamed)
        }
    }

    /// Resuming on a live session: the request is the prompt, the completed
    /// tool call with its answer, and the streamed text as an assistant
    /// prefix — nothing else, and no thinking. The continuation lands in the
    /// same assistant slot as the prefix, so the next turn stays serializable.
    #[test]
    fn continue_on_a_live_session_resumes_from_the_seeded_context() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" continuation")], None).await;
            rig.session.session.messages =
                interrupted_transcript(&["toolu_1"], &["toolu_1"], "partial re");

            let (final_text, had_error, events, streamed) = rig
                .continue_turn(
                    "hello",
                    "partial re",
                    &[continued("toolu_1", "{}", "a.txt", false)],
                    &[],
                )
                .await;

            assert_eq!(final_text, " continuation");
            assert!(!had_error);
            assert_eq!(streamed, " continuation");
            assert!(is_final(&events));

            // What the model received: prompt, tool call, answer, prefix.
            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec!["user", "assistant", "user", "assistant"]
            );
            assert_eq!(request_text(&seen.messages[0]), "hello");
            assert_eq!(seen.messages[1]["content"][0]["type"], "tool_use");
            assert_eq!(seen.messages[1]["content"][0]["id"], "toolu_1");
            assert_eq!(seen.messages[2]["content"][0]["type"], "tool_result");
            assert_eq!(seen.messages[2]["content"][0]["tool_use_id"], "toolu_1");
            // The prefix is the assistant prefill; the response is only the rest.
            assert_eq!(request_text(&seen.messages[3]), "partial re");

            // The transcript stays a single assistant message per round: the
            // prefix and the continuation are merged back together.
            let transcript = rig.transcript();
            assert_eq!(transcript.len(), 4);
            let Message::Assistant(a) = &transcript[3] else {
                panic!("expected merged assistant message");
            };
            assert_eq!(a.text_content(), "partial re continuation");
            assert_ne!(a.stop_reason, StopReason::Error);

            rig.cleanup();
        });
    }

    /// Dangling tool calls (started, never answered) must not reach the
    /// request: the walk keeps only the turn's answered work. A second
    /// continue cannot stack the prefix twice: the old prefix text is
    /// replaced, not repeated. (Turns past the target are cut too — the
    /// delete-alignment pin lives in
    /// `continue_with_newer_turns_cuts_back_to_the_target_turn_and_succeeds`.)
    #[test]
    fn continue_drops_dangling_calls_from_the_interrupted_turn() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" again")], None).await;
            rig.session.session.messages =
                interrupted_transcript(&["t1", "t2"], &["t1"], "partial");

            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "hello",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &[],
                )
                .await;

            assert_eq!(final_text, " again");
            assert!(!had_error);

            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec!["user", "assistant", "user", "assistant"]
            );
            // Only the answered call stays; the dangling `t2` is gone.
            let tool_uses = seen.messages[1]["content"]
                .as_array()
                .unwrap()
                .iter()
                .filter(|b| b["type"] == "tool_use")
                .count();
            assert_eq!(tool_uses, 1, "dangling tool call must be dropped");
            assert_eq!(request_text(&seen.messages[3]), "partial");

            rig.cleanup();
        });
    }

    /// Story X (PO 裁定 2026-12-30 03:58): the UI deletes messages in its own
    /// view only — the backend is never told, so the transcript keeps turns
    /// the user no longer sees. A continue whose target has newer turns in
    /// the transcript cuts them away and SUCCEEDS: the transcript ends up
    /// aligned with the UI again. This pins the delete-alignment path — do
    /// not re-add a rejection guard here (a guard turned this legitimate
    /// continue into an error that only a process restart cleared).
    #[test]
    fn continue_with_newer_turns_cuts_back_to_the_target_turn_and_succeeds() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" again")], None).await;
            let mut messages = interrupted_transcript(&["t1", "t2"], &["t1"], "partial");
            // Turns the UI deleted while the backend transcript kept them.
            messages.push(Message::User(UserMessage::text("next q")));
            messages.push(Message::Assistant(AssistantMessage {
                content: vec![ContentBlock::Text {
                    text: "next a".into(),
                }],
                ..AssistantMessage::empty()
            }));
            rig.session.session.messages = messages;

            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "hello",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &[],
                )
                .await;

            assert_eq!(final_text, " again");
            assert!(!had_error);

            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec!["user", "assistant", "user", "assistant"]
            );
            // The deleted turns never reach the request, and only the
            // answered call stays — the dangling `t2` is dropped.
            let tool_uses = seen.messages[1]["content"]
                .as_array()
                .unwrap()
                .iter()
                .filter(|b| b["type"] == "tool_use")
                .count();
            assert_eq!(tool_uses, 1, "dangling tool call must be dropped");
            let all_text = seen
                .messages
                .iter()
                .map(request_text)
                .collect::<Vec<_>>()
                .join("|");
            assert!(
                !all_text.contains("next q"),
                "deleted turn leaked: {all_text}"
            );
            assert!(
                !all_text.contains("next a"),
                "deleted turn leaked: {all_text}"
            );
            assert_eq!(request_text(&seen.messages[3]), "partial");

            // The transcript is re-aligned with the UI: prompt, answered tool
            // work, the merged reply — the deleted turns are gone from the
            // context too, not just from the request.
            let transcript = rig.transcript();
            assert_eq!(transcript.len(), 4);
            assert!(matches!(&transcript[0], Message::User(u) if u.text_content() == "hello"));
            assert!(matches!(&transcript[1], Message::Assistant(_)));
            assert!(matches!(&transcript[2], Message::ToolResult(_)));
            let Message::Assistant(a) = &transcript[3] else {
                panic!("expected merged assistant message");
            };
            assert_eq!(a.text_content(), "partial again");

            rig.cleanup();
        });
    }

    /// D1: a record that lost the turn to continue (the interrupted question
    /// was dropped as unanswered while the record was seeded) must not get
    /// the turn appended behind a stale record — the request would carry
    /// rounds the UI has deleted. The report becomes the new baseline: the
    /// request is the view plus the reconstructed turn, and a follow-up
    /// question's request runs on the new baseline too.
    #[test]
    fn continue_rebuilds_a_drifted_record_from_the_report() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(
                vec![Reply::Text(" resumed"), Reply::Text(" follow up")],
                None,
            )
            .await;
            // The record after the restart: seeded from an older report that
            // still had the pair the UI has since deleted.
            let seeded = rig.session.seed_history_if_empty(&[
                hist_user("kept question"),
                hist_assistant("kept answer", vec![]),
                hist_user("deleted question"),
                hist_assistant("deleted answer", vec![]),
            ]);
            assert_eq!(seeded, 4);

            // The view: the deleted pair is gone, and the interrupted
            // question carries no answer, so the report lacks it too.
            let history = vec![
                hist_user("kept question"),
                hist_assistant("kept answer", vec![]),
            ];
            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn("interrupted question", "partial", &[], &history)
                .await;
            assert_eq!(final_text, " resumed");
            assert!(!had_error);

            // The request is the view plus the reconstructed turn — the
            // deleted rounds never reach it.
            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec!["user", "assistant", "user", "assistant"]
            );
            assert_eq!(request_text(&seen.messages[0]), "kept question");
            assert_eq!(request_text(&seen.messages[1]), "kept answer");
            assert_eq!(request_text(&seen.messages[2]), "interrupted question");
            assert_eq!(request_text(&seen.messages[3]), "partial");

            // The new baseline is on the record: the follow-up question's
            // request carries no deleted rounds either.
            rig.session
                .run_turn("follow up question", &[], |_| {})
                .await
                .unwrap();
            let seen = rig.next_request();
            assert_eq!(request_text(&seen.messages[4]), "follow up question");
            let all_text = seen
                .messages
                .iter()
                .map(request_text)
                .collect::<Vec<_>>()
                .join("|");
            assert!(
                !all_text.contains("deleted"),
                "deleted rounds leaked after the rebuild: {all_text}"
            );

            rig.cleanup();
        });
    }

    /// Story X, the front side: rounds the UI deleted BEFORE the interrupted
    /// turn must not ride along. A live record that still holds the turn is
    /// trimmed to where the view starts — in the request and on the record.
    #[test]
    fn continue_trims_deleted_rounds_before_the_target() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" again")], None).await;
            // Live record: a round the UI has since deleted, a kept round,
            // then the interrupted turn with its answered tool work.
            let mut messages = vec![
                Message::User(UserMessage::text("deleted question")),
                Message::Assistant(AssistantMessage {
                    content: vec![ContentBlock::Text {
                        text: "deleted answer".into(),
                    }],
                    ..AssistantMessage::empty()
                }),
                Message::User(UserMessage::text("kept question")),
                Message::Assistant(AssistantMessage {
                    content: vec![ContentBlock::Text {
                        text: "kept answer".into(),
                    }],
                    ..AssistantMessage::empty()
                }),
            ];
            messages.extend(interrupted_transcript(&["t1"], &["t1"], "partial"));
            rig.session.session.messages = messages;

            // The view: the kept round, then the interrupted turn (no
            // answer, so the report ends there).
            let history = vec![
                hist_user("kept question"),
                hist_assistant("kept answer", vec![]),
            ];
            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "hello",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &history,
                )
                .await;
            assert_eq!(final_text, " again");
            assert!(!had_error);

            // The request starts at the view: no deleted rounds ahead of the
            // kept one.
            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec![
                    "user",
                    "assistant",
                    "user",
                    "assistant",
                    "user",
                    "assistant"
                ]
            );
            assert_eq!(request_text(&seen.messages[0]), "kept question");
            assert_eq!(request_text(&seen.messages[1]), "kept answer");
            assert_eq!(request_text(&seen.messages[2]), "hello");
            assert_eq!(seen.messages[3]["content"][0]["type"], "tool_use");
            assert_eq!(request_text(&seen.messages[5]), "partial");
            let all_text = seen
                .messages
                .iter()
                .map(request_text)
                .collect::<Vec<_>>()
                .join("|");
            assert!(
                !all_text.contains("deleted"),
                "deleted round leaked: {all_text}"
            );

            // The trim landed on the record too, not just the request.
            let transcript = rig.transcript();
            assert_eq!(transcript.len(), 6);
            assert!(matches!(
                &transcript[0],
                Message::User(u) if u.text_content() == "kept question"
            ));
            assert!(matches!(&transcript[1], Message::Assistant(_)));
            assert!(matches!(&transcript[2], Message::User(_)));
            assert!(matches!(&transcript[3], Message::Assistant(_)));
            assert!(matches!(&transcript[4], Message::ToolResult(_)));
            let Message::Assistant(a) = &transcript[5] else {
                panic!("expected merged assistant message");
            };
            assert_eq!(a.text_content(), "partial again");

            rig.cleanup();
        });
    }

    /// Known boundary, pinned on purpose: the turn to continue is still in a
    /// live record, but the UI deleted a round BETWEEN two kept rounds. The
    /// trim only cuts ahead of the view's first entry, so a middle deletion
    /// still rides along in the continue request. Closing this hole needs
    /// record-rewrite semantics beyond this change (PO 裁定：只钉现状).
    #[test]
    fn known_boundary_middle_deletions_still_sent_on_continue() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" again")], None).await;
            // Live record: kept round A, a round the UI deleted (B) sitting
            // between A and kept round C, then the interrupted turn.
            let mut messages = vec![
                Message::User(UserMessage::text("kept a question")),
                Message::Assistant(AssistantMessage {
                    content: vec![ContentBlock::Text {
                        text: "kept a answer".into(),
                    }],
                    ..AssistantMessage::empty()
                }),
                Message::User(UserMessage::text("deleted b question")),
                Message::Assistant(AssistantMessage {
                    content: vec![ContentBlock::Text {
                        text: "deleted b answer".into(),
                    }],
                    ..AssistantMessage::empty()
                }),
                Message::User(UserMessage::text("kept c question")),
                Message::Assistant(AssistantMessage {
                    content: vec![ContentBlock::Text {
                        text: "kept c answer".into(),
                    }],
                    ..AssistantMessage::empty()
                }),
            ];
            messages.extend(interrupted_transcript(&["t1"], &["t1"], "partial"));
            rig.session.session.messages = messages;

            // The view: A and C kept, B gone.
            let history = vec![
                hist_user("kept a question"),
                hist_assistant("kept a answer", vec![]),
                hist_user("kept c question"),
                hist_assistant("kept c answer", vec![]),
            ];
            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "hello",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &history,
                )
                .await;
            assert_eq!(final_text, " again");
            assert!(!had_error);

            // Current behavior: the record still holds the turn, so the live
            // path runs and the middle deletion rides along.
            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec![
                    "user",
                    "assistant",
                    "user",
                    "assistant",
                    "user",
                    "assistant",
                    "user",
                    "assistant",
                    "user",
                    "assistant"
                ]
            );
            assert_eq!(request_text(&seen.messages[0]), "kept a question");
            assert_eq!(request_text(&seen.messages[2]), "deleted b question");
            assert_eq!(request_text(&seen.messages[3]), "deleted b answer");
            assert_eq!(request_text(&seen.messages[4]), "kept c question");
            assert_eq!(request_text(&seen.messages[6]), "hello");
            let all_text = seen
                .messages
                .iter()
                .map(request_text)
                .collect::<Vec<_>>()
                .join("|");
            assert!(
                all_text.contains("deleted b answer"),
                "boundary expectation broken (middle deletion no longer sent): {all_text}"
            );

            // The record keeps the deleted round too; only the turn's tail is
            // merged.
            let transcript = rig.transcript();
            assert_eq!(transcript.len(), 10);
            assert!(matches!(
                &transcript[0],
                Message::User(u) if u.text_content() == "kept a question"
            ));
            assert!(matches!(
                &transcript[2],
                Message::User(u) if u.text_content() == "deleted b question"
            ));
            let Message::Assistant(a) = &transcript[9] else {
                panic!("expected merged assistant message");
            };
            assert_eq!(a.text_content(), "partial again");

            rig.cleanup();
        });
    }

    /// A cold session (transcript rebuilt empty, e.g. after a process restart)
    /// reconstructs the whole turn from what the UI reports: prompt, tool call
    /// with its arguments, the tool's answer, then the prefix.
    #[test]
    fn continue_rebuilds_the_turn_in_a_cold_session() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" resumed")], None).await;
            assert!(rig.transcript().is_empty(), "cold session starts empty");

            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "hello",
                    "partial",
                    &[continued("t1", r#"{"path":"a.txt"}"#, "listing", false)],
                    &[],
                )
                .await;

            assert_eq!(final_text, " resumed");
            assert!(!had_error);

            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec!["user", "assistant", "user", "assistant"]
            );
            assert_eq!(seen.messages[1]["content"][0]["type"], "tool_use");
            assert_eq!(seen.messages[1]["content"][0]["name"], "ls");
            assert_eq!(
                seen.messages[1]["content"][0]["input"],
                serde_json::json!({ "path": "a.txt" })
            );
            assert_eq!(seen.messages[2]["content"][0]["type"], "tool_result");
            assert_eq!(
                seen.messages[2]["content"][0]["content"].as_str(),
                Some("listing")
            );
            assert_eq!(request_text(&seen.messages[3]), "partial");

            rig.cleanup();
        });
    }

    /// When the resume request itself fails, the seeded context rolls back
    /// completely: the next turn must not inherit a half-built transcript.
    #[test]
    fn continue_failure_rolls_the_seed_back() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![REJECTED], None).await;
            let before = interrupted_transcript(&["t1"], &["t1"], "partial");
            rig.session.session.messages = before.clone();

            let (final_text, had_error, events, streamed) = rig
                .continue_turn(
                    "hello",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &[],
                )
                .await;

            assert!(had_error);
            assert_eq!(final_text, "");
            assert_eq!(streamed, "");
            assert!(api_error_of(&events).is_some());
            assert!(!is_final(&events));

            // The rollback restores the transcript's shape — the same
            // messages by role and content — but not the same message
            // objects: the live path replaces the partial prefix with a
            // freshly pushed assistant, and the rollback truncate keeps it
            // (seeding never grows the transcript past its pre-attempt
            // length). That object's timestamp is wall-clock metadata taken
            // at push time and never reaches the model, so byte-for-byte
            // equality races the millisecond clock and flakes whenever the
            // fixture build and the prefix push straddle a boundary (seen on
            // CI run 52576541469). Compare with the volatile timestamp
            // ignored; everything else (role, content, tool ids, usage,
            // stop reason) still matches exactly.
            assert_eq!(rig.transcript().len(), before.len());
            for (got, want) in rig.transcript().iter().zip(&before) {
                let mut got = serde_json::to_value(got).unwrap();
                let mut want = serde_json::to_value(want).unwrap();
                for value in [&mut got, &mut want] {
                    if let serde_json::Value::Object(fields) = value {
                        fields.remove("timestamp");
                    }
                }
                assert_eq!(got, want);
            }

            rig.cleanup();
        });
    }

    /// The turn to continue opens the conversation: the UI has no rounds
    /// ahead of it to report, so the report arrives empty — and a restarted
    /// record that kept later rounds must not keep them as context either.
    /// The baseline ahead of the turn is empty; the record is rebuilt down
    /// to it (the X3 shape).
    #[test]
    fn continue_first_message_target_rebuilds_an_empty_view_record() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" resumed")], None).await;
            // The record after the restart: the first question was dropped
            // as unanswered, only the second round survived the seed.
            rig.session.seed_history_if_empty(&[
                hist_user("second question"),
                hist_assistant("second answer", vec![]),
            ]);

            // The UI: the interrupted first question is the conversation's
            // first message — nothing ahead of it to report.
            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn("first question", "partial", &[], &[])
                .await;
            assert_eq!(final_text, " resumed");
            assert!(!had_error);

            // The request is just the turn: no second-round context.
            let seen = rig.next_request();
            assert_eq!(roles(&seen.messages), vec!["user", "assistant"]);
            assert_eq!(request_text(&seen.messages[0]), "first question");
            assert_eq!(request_text(&seen.messages[1]), "partial");
            let all_text = seen
                .messages
                .iter()
                .map(request_text)
                .collect::<Vec<_>>()
                .join("|");
            assert!(
                !all_text.contains("second"),
                "rounds ahead of a first-message turn leaked: {all_text}"
            );

            // The new baseline is on the record: the stale rounds are gone.
            let transcript = rig.transcript();
            assert_eq!(transcript.len(), 2);
            assert!(matches!(
                &transcript[0],
                Message::User(u) if u.text_content() == "first question"
            ));
            let Message::Assistant(a) = &transcript[1] else {
                panic!("expected merged assistant message");
            };
            assert_eq!(a.text_content(), "partial resumed");

            rig.cleanup();
        });
    }

    /// The turn to continue is live in the record, but the UI deleted the
    /// only round ahead of it: the report arrives empty, and the empty view
    /// means the baseline ahead of the turn is empty — the record is
    /// trimmed in front right down to the turn (the X4 shape).
    #[test]
    fn continue_empty_view_trims_the_live_record_to_the_turn() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" again")], None).await;
            // Live record: a round the UI has since deleted, then the
            // interrupted turn with its answered tool work.
            let mut messages = vec![
                Message::User(UserMessage::text("deleted question")),
                Message::Assistant(AssistantMessage {
                    content: vec![ContentBlock::Text {
                        text: "deleted answer".into(),
                    }],
                    ..AssistantMessage::empty()
                }),
            ];
            messages.extend(interrupted_transcript(&["t1"], &["t1"], "partial"));
            rig.session.session.messages = messages;

            // The UI deleted the round ahead of the turn — nothing to
            // report.
            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "hello",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &[],
                )
                .await;
            assert_eq!(final_text, " again");
            assert!(!had_error);

            // The request starts at the turn: no deleted round ahead of it.
            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec!["user", "assistant", "user", "assistant"]
            );
            assert_eq!(request_text(&seen.messages[0]), "hello");
            assert_eq!(seen.messages[1]["content"][0]["type"], "tool_use");
            assert_eq!(request_text(&seen.messages[3]), "partial");
            let all_text = seen
                .messages
                .iter()
                .map(request_text)
                .collect::<Vec<_>>()
                .join("|");
            assert!(
                !all_text.contains("deleted"),
                "deleted round leaked ahead of the turn: {all_text}"
            );

            // The trim landed on the record too.
            let transcript = rig.transcript();
            assert_eq!(transcript.len(), 4);
            assert!(matches!(
                &transcript[0],
                Message::User(u) if u.text_content() == "hello"
            ));
            let Message::Assistant(a) = &transcript[3] else {
                panic!("expected merged assistant message");
            };
            assert_eq!(a.text_content(), "partial again");

            rig.cleanup();
        });
    }

    /// A failed continue on a record the gate rebuilt rolls back to the
    /// replayed view itself — not to the pre-call length, which the replay
    /// moved (a rebuilt turn with tool steps is longer than the record it
    /// replaced, so cutting at the pre-call length would strand a
    /// half-finished turn with unanswered tool calls). A retry then runs on
    /// the clean view.
    #[test]
    fn continue_failure_on_a_rebuilt_record_rolls_back_to_the_view() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![REJECTED, Reply::Text(" ok")], None).await;
            // The record after the restart: seeded from a stale report that
            // still had a pair the UI has since deleted; the interrupted
            // turn is not in it.
            rig.session.seed_history_if_empty(&[
                hist_user("kept question"),
                hist_assistant("kept answer", vec![]),
                hist_user("deleted question"),
                hist_assistant("deleted answer", vec![]),
            ]);

            // The view: only the kept round.
            let history = vec![
                hist_user("kept question"),
                hist_assistant("kept answer", vec![]),
            ];
            let (final_text, had_error, events, _streamed) = rig
                .continue_turn(
                    "interrupted question",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &history,
                )
                .await;
            assert!(had_error);
            assert_eq!(final_text, "");
            assert!(api_error_of(&events).is_some());

            // The rollback lands on the replayed view exactly: no deleted
            // rounds, no half turn, no tool call without its answer.
            let transcript = rig.transcript();
            assert_eq!(transcript.len(), 2);
            assert!(matches!(
                &transcript[0],
                Message::User(u) if u.text_content() == "kept question"
            ));
            assert!(matches!(&transcript[1], Message::Assistant(_)));

            // A retry succeeds from the same view, and no deleted text
            // rides.
            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "interrupted question",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &history,
                )
                .await;
            assert_eq!(final_text, " ok");
            assert!(!had_error);
            let seen = rig.next_request();
            assert_eq!(
                roles(&seen.messages),
                vec![
                    "user",
                    "assistant",
                    "user",
                    "assistant",
                    "user",
                    "assistant"
                ]
            );
            assert_eq!(request_text(&seen.messages[2]), "interrupted question");
            assert_eq!(seen.messages[3]["content"][0]["type"], "tool_use");
            assert_eq!(request_text(&seen.messages[5]), "partial");
            let all_text = seen
                .messages
                .iter()
                .map(request_text)
                .collect::<Vec<_>>()
                .join("|");
            assert!(
                !all_text.contains("deleted"),
                "deleted round leaked after the retry: {all_text}"
            );

            rig.cleanup();
        });
    }

    // -----------------------------------------------------------------------
    // Story S「重启后上下文续上」: the UI-reported conversation history
    // -----------------------------------------------------------------------

    /// One history entry as the UI reports it.
    fn hist_user(content: &str) -> HistoryMessage {
        HistoryMessage {
            role: "user".to_string(),
            content: content.to_string(),
            tools: vec![],
        }
    }

    fn hist_assistant(content: &str, tools: Vec<ContinuedTool>) -> HistoryMessage {
        HistoryMessage {
            role: "assistant".to_string(),
            content: content.to_string(),
            tools,
        }
    }

    /// The report maps 1:1 onto the transcript in the UI's order: user text as
    /// a user turn, an assistant bubble's completed tool steps as the
    /// tool_use/tool_result pair and its text as a text block after them.
    #[test]
    fn history_assembles_in_the_ui_order_with_tool_pairs() {
        let report = vec![
            hist_user("first question"),
            hist_assistant(
                "first answer",
                vec![continued("t1", r#"{"path":"a.txt"}"#, "listing", false)],
            ),
            hist_user("second question"),
            hist_assistant("second answer", vec![]),
        ];
        let (messages, skipped) = assemble_history(&report);
        assert_eq!(skipped, 0);
        assert_eq!(messages.len(), 6);
        assert!(matches!(&messages[0], Message::User(u) if u.text_content() == "first question"));
        assert!(matches!(
            &messages[1],
            Message::Assistant(a)
                if matches!(
                    &a.content[0],
                    ContentBlock::ToolCall { id, name, .. } if id == "t1" && name == "ls"
                )
        ));
        assert!(matches!(
            &messages[2],
            Message::ToolResult(t) if t.tool_call_id == "t1" && !t.is_error
        ));
        assert!(matches!(
            &messages[3],
            Message::Assistant(a) if a.text_content() == "first answer"
        ));
        assert!(matches!(
            &messages[4],
            Message::User(u) if u.text_content() == "second question"
        ));
        assert!(matches!(
            &messages[5],
            Message::Assistant(a) if a.text_content() == "second answer"
        ));
    }

    /// A user turn the model never answered is dropped — the same rollback a
    /// live session applies to a failed turn that produced nothing
    /// (`forget_failed_tail`) — both when a later turn follows and at the end
    /// of the report (the turn being sent always contributes the next user
    /// message). An answered turn stays.
    #[test]
    fn history_drops_unanswered_user_turns() {
        let report = vec![
            hist_user("q1"),
            hist_assistant("a1", vec![]),
            hist_user("failed round, nothing streamed"),
            hist_user("q2"),
            hist_assistant("a2", vec![]),
            hist_user("trailing unanswered"),
        ];
        let (messages, _skipped) = assemble_history(&report);
        let texts: Vec<String> = messages
            .iter()
            .map(|m| match m {
                Message::User(u) => u.text_content(),
                Message::Assistant(a) => a.text_content(),
                Message::ToolResult(_) => String::new(),
            })
            .collect();
        assert_eq!(texts, vec!["q1", "a1", "q2", "a2"]);
    }

    /// Unusable entries are skipped, the rest still seeds (S4 degradation):
    /// system entries, empty user text, a pure failure bubble (no text, no
    /// completed tools), a tool step whose raw input is not JSON (mapped to
    /// empty arguments, B2 precedent).
    #[test]
    fn history_skips_unusable_entries_and_keeps_the_rest() {
        let report = vec![
            HistoryMessage {
                role: "system".to_string(),
                content: "noise".to_string(),
                tools: vec![],
            },
            hist_user("   "),
            hist_assistant("", vec![]),
            hist_user("q1"),
            hist_assistant(
                "a1",
                vec![ContinuedTool {
                    id: "t1".to_string(),
                    name: "ls".to_string(),
                    input: Some("not json".to_string()),
                    result: Some("out".to_string()),
                    is_error: false,
                }],
            ),
        ];
        let (messages, skipped) = assemble_history(&report);
        assert_eq!(skipped, 3);
        // q1 → tool pair (call + result) → a1 text.
        assert_eq!(messages.len(), 4);
        assert!(matches!(&messages[0], Message::User(u) if u.text_content() == "q1"));
        let Message::Assistant(a) = &messages[1] else {
            panic!("assistant expected");
        };
        assert!(matches!(
            &a.content[0],
            ContentBlock::ToolCall { arguments, .. } if *arguments == serde_json::json!({})
        ));
        assert!(matches!(&messages[2], Message::ToolResult(t) if t.tool_call_id == "t1"));
        assert!(matches!(&messages[3], Message::Assistant(a) if a.text_content() == "a1"));
    }

    /// An empty report maps to nothing.
    #[test]
    fn an_empty_history_report_maps_to_nothing() {
        let (messages, skipped) = assemble_history(&[]);
        assert!(messages.is_empty());
        assert_eq!(skipped, 0);
    }

    /// Seeding only touches an empty transcript: a warm session (its own turns
    /// are the authority) is left byte-for-byte alone, a cold session takes
    /// the report.
    #[test]
    fn history_seed_only_touches_an_empty_transcript() {
        let (_guard, _clean) = fresh();
        let mut session = BuiltinSession::new(None, None, ".", &resolve_config());

        let report = vec![hist_user("q1"), hist_assistant("a1", vec![])];
        assert_eq!(session.seed_history_if_empty(&report), 2);
        assert_eq!(session.session.messages.len(), 2);

        // Warm: ignored, untouched — and a second seed does not stack.
        assert_eq!(session.seed_history_if_empty(&report), 0);
        assert_eq!(session.session.messages.len(), 2);

        session.session.messages.clear();
        assert_eq!(session.seed_history_if_empty(&report), 2);
        assert_eq!(session.session.messages.len(), 2);
    }

    /// S1/S3: after a restart (cold transcript) the first send's request
    /// carries the reported history ahead of the new prompt — same messages,
    /// same order as the UI.
    #[test]
    fn send_after_a_restart_carries_the_reported_history() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" fresh answer")], None).await;
            let report = vec![
                hist_user("first question"),
                hist_assistant("first answer", vec![continued("t1", "{}", "a.txt", false)]),
            ];
            // q1 → tool pair → a1.
            assert_eq!(rig.session.seed_history_if_empty(&report), 4);

            let (final_text, had_error) = rig
                .session
                .run_turn("second question", &[], |_| {})
                .await
                .unwrap();
            assert_eq!(final_text, " fresh answer");
            assert!(!had_error);

            let seen = rig.next_request();
            // q1 → tool_use t1 → tool_result → a1 → the new prompt, in order.
            assert_eq!(
                seen.roles(),
                vec!["user", "assistant", "user", "assistant", "user"]
            );
            assert_eq!(request_text(&seen.messages[0]), "first question");
            assert_eq!(seen.messages[1]["content"][0]["type"], "tool_use");
            assert_eq!(seen.messages[1]["content"][0]["id"], "t1");
            assert_eq!(seen.messages[2]["content"][0]["type"], "tool_result");
            assert_eq!(seen.messages[2]["content"][0]["tool_use_id"], "t1");
            assert_eq!(request_text(&seen.messages[3]), "first answer");
            assert_eq!(request_text(&seen.messages[4]), "second question");

            rig.cleanup();
        });
    }

    /// S5: no report — the cold-send request stays exactly what it was before
    /// story S: the bare prompt (one user message).
    #[test]
    fn send_without_a_report_stays_the_bare_prompt() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" ok")], None).await;
            rig.session
                .run_turn("only question", &[], |_| {})
                .await
                .unwrap();
            let seen = rig.next_request();
            assert_eq!(seen.roles(), vec!["user"]);
            assert_eq!(request_text(&seen.messages[0]), "only question");
            rig.cleanup();
        });
    }

    /// S2: after a restart, continuing the interrupted round seeds the
    /// reported history first and reconstructs the turn behind it — the
    /// request is history + prompt + tool work + prefix.
    #[test]
    fn continue_after_a_restart_seeds_history_then_the_turn() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" resumed")], None).await;
            assert!(rig.transcript().is_empty(), "cold session starts empty");

            let history = vec![
                hist_user("earlier question"),
                hist_assistant("earlier answer", vec![]),
            ];
            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "the interrupted question",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &history,
                )
                .await;
            assert_eq!(final_text, " resumed");
            assert!(!had_error);

            let seen = rig.next_request();
            assert_eq!(
                seen.roles(),
                vec![
                    "user",
                    "assistant",
                    "user",
                    "assistant",
                    "user",
                    "assistant"
                ]
            );
            assert_eq!(request_text(&seen.messages[0]), "earlier question");
            assert_eq!(request_text(&seen.messages[1]), "earlier answer");
            assert_eq!(request_text(&seen.messages[2]), "the interrupted question");
            assert_eq!(seen.messages[3]["content"][0]["type"], "tool_use");
            assert_eq!(request_text(&seen.messages[5]), "partial");

            rig.cleanup();
        });
    }

    /// S4: a continue whose request fails rolls the seeded history back too,
    /// so a retry re-seeds it from the fresh report instead of stacking onto
    /// the remains.
    #[test]
    fn continue_history_failure_rolls_back_and_a_retry_reseeds() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![REJECTED, Reply::Text(" resumed")], None).await;
            let history = vec![
                hist_user("earlier question"),
                hist_assistant("earlier answer", vec![]),
            ];

            let (final_text, had_error, events, _streamed) =
                rig.continue_turn("q", "partial", &[], &history).await;
            assert!(had_error);
            assert_eq!(final_text, "");
            assert!(api_error_of(&events).is_some());
            assert!(
                rig.transcript().is_empty(),
                "the failed attempt must roll all the way back, got {} messages",
                rig.transcript().len()
            );

            let (final_text, had_error, _events, _streamed) =
                rig.continue_turn("q", "partial", &[], &history).await;
            assert_eq!(final_text, " resumed");
            assert!(!had_error);

            let seen = rig.next_request();
            assert_eq!(seen.roles(), vec!["user", "assistant", "user", "assistant"]);
            assert_eq!(request_text(&seen.messages[0]), "earlier question");
            assert_eq!(request_text(&seen.messages[1]), "earlier answer");
            assert_eq!(request_text(&seen.messages[2]), "q");
            assert_eq!(request_text(&seen.messages[3]), "partial");

            rig.cleanup();
        });
    }

    /// A live session is the authority: its transcript already holds the
    /// interrupted turn, so the report is ignored — even when it repeats the
    /// exact same prompt text (the seeded history must not be mistaken for
    /// the turn's own context; the request stays the live shape).
    #[test]
    fn continue_on_a_live_session_ignores_the_history_report() {
        let (_guard, _clean) = fresh();
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        rt.block_on(async {
            let mut rig = on_gateway_key(vec![Reply::Text(" again")], None).await;
            rig.session.session.messages = interrupted_transcript(&["t1"], &["t1"], "partial");
            let before = rig.transcript().len();

            let history = vec![
                hist_user("hello"),
                hist_assistant("an older answer", vec![]),
            ];
            let (final_text, had_error, _events, _streamed) = rig
                .continue_turn(
                    "hello",
                    "partial",
                    &[continued("t1", "{}", "a.txt", false)],
                    &history,
                )
                .await;
            assert_eq!(final_text, " again");
            assert!(!had_error);

            // The live shape: prompt, tool pair, prefix — nothing appended.
            let seen = rig.next_request();
            assert_eq!(seen.roles(), vec!["user", "assistant", "user", "assistant"]);
            let all_text = seen
                .messages
                .iter()
                .map(request_text)
                .collect::<Vec<_>>()
                .join("|");
            assert!(
                !all_text.contains("an older answer"),
                "the history report leaked into a live resume: {all_text}"
            );
            // The turn's remains were re-seeded and the continuation merged
            // into the prefix slot: the transcript length is unchanged.
            assert_eq!(rig.transcript().len(), before);

            rig.cleanup();
        });
    }

    /// The merge that folds the seeded prefix and the continuation into one
    /// assistant message: the continuation's thinking has no valid spot behind
    /// a text prefix and is dropped; its stop reason and usage win; a
    /// `tool_result` between two assistants keeps them apart.
    #[test]
    fn merge_consecutive_assistants_folds_prefix_and_continuation() {
        let merged_pair = vec![
            Message::User(UserMessage::text("hello")),
            Message::Assistant(AssistantMessage {
                content: vec![ContentBlock::Text {
                    text: "partial ".into(),
                }],
                ..AssistantMessage::empty()
            }),
            Message::Assistant(AssistantMessage {
                content: vec![
                    ContentBlock::Thinking {
                        thinking: "hmm".into(),
                        thinking_signature: "sig".into(),
                        redacted: false,
                    },
                    ContentBlock::Text {
                        text: "rest".into(),
                    },
                ],
                ..AssistantMessage::empty()
            }),
        ];
        let mut messages = merged_pair;
        merge_consecutive_assistants(&mut messages);
        assert_eq!(messages.len(), 2);
        let Message::Assistant(a) = &messages[1] else {
            panic!("expected merged assistant message");
        };
        assert_eq!(a.text_content(), "partial rest");
        assert!(
            !a.content
                .iter()
                .any(|c| matches!(c, ContentBlock::Thinking { .. })),
            "thinking must not follow the text prefix"
        );

        // A tool result between two assistants is a boundary, not a merge.
        let mut separated = vec![
            Message::Assistant(AssistantMessage {
                content: vec![tool_call("t1")],
                ..AssistantMessage::empty()
            }),
            tool_result("t1"),
            Message::Assistant(AssistantMessage::empty()),
        ];
        merge_consecutive_assistants(&mut separated);
        assert_eq!(separated.len(), 3);
    }
}

mod engine;
mod pixie_gateway;
mod remote;
mod search;
mod summarizer;

use chrono::{DateTime, Datelike, Local, NaiveDate, TimeZone, Utc};
use engine::builtin::{
    init_builtin_sessions, BuiltinSession, BuiltinSessionMap, ContinuedTool, HistoryMessage,
};
use engine::{
    bind_conversation_engine, check_all_engines, conversation_engine_id,
    init_conversation_engine_map, normalize_engine_id, set_conversation_model,
    ConversationEngineMap, EngineStatus, NormalizedEvent,
};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::PathBuf;
use std::sync::Arc;
use tauri::{AppHandle, Emitter, Manager};
use tokio::sync::Mutex;
use tokio_util::sync::CancellationToken;

// ---------------------------------------------------------------------------
// Android file attachment notes
// ---------------------------------------------------------------------------

// NOTE: a native Android SAF folder-picker (FolderPickerPlugin.kt + Rust glue)
// was attempted but had unresolved Tauri plugin generic type errors, so it was
// removed. A default working directory is auto-created from
// `get_default_workspace_path` on Android (the app data dir), so chat works
// without an explicit picker. Uploaded/pasted files are persisted by the
// frontend through save_uploaded_file/save_pasted_image instead.

// ---------------------------------------------------------------------------
// Data types shared with the frontend
// ---------------------------------------------------------------------------

/// Frontend app settings + workspace/session state, persisted as `config.json`.
/// Each field is optional/defaults so older files (or partial writes) still load.
/// `engine_model_configs` carries per-engine env overrides (incl. API keys) as an
/// opaque JSON blob — the frontend owns that schema.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct AppConfig {
    #[serde(default)]
    pub theme: Option<String>,
    #[serde(default)]
    pub system_prompt: Option<String>,
    #[serde(default)]
    pub default_engine: Option<String>,
    #[serde(default)]
    pub engine_model_configs: serde_json::Value,
    #[serde(default)]
    pub workspaces: Vec<serde_json::Value>,
    #[serde(default)]
    pub active_workspace_id: Option<String>,
    /// Engine ids that have previously passed a readiness probe (logged in +
    /// working). The frontend uses this to skip a billable ping on launch for
    /// returning users, and removes an id when a later probe fails.
    #[serde(default)]
    pub known_ready_engines: Vec<String>,
    /// Path to the conversation-note archive directory. If unset, notes are
    /// written to a hidden folder in the app data dir. Internal only — the UI
    /// never shows or asks for this path.
    #[serde(default)]
    pub vault_path: Option<String>,
}

/// One line of `history.jsonl`: a conversation (full, with messages) and the
/// workspace path it belongs to. The conversation is an opaque JSON value so the
/// frontend stays the single source of truth for the message schema.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HistoryEntry {
    pub workspace_id: String,
    pub conversation: serde_json::Value,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct EngineStatusResponse {
    pub id: String,
    pub display_name: String,
    pub available: bool,
    pub version: Option<String>,
    pub path: Option<String>,
    pub error: Option<String>,
    #[serde(default)]
    pub auth_state: engine::AuthState,
    #[serde(default)]
    pub probe_error: Option<String>,
}

impl From<EngineStatus> for EngineStatusResponse {
    fn from(s: EngineStatus) -> Self {
        Self {
            id: s.id,
            display_name: s.display_name,
            available: s.available,
            version: s.version,
            path: s.path,
            error: s.error,
            auth_state: s.auth_state,
            probe_error: s.probe_error,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ResponseChunk {
    pub conversation_id: String,
    pub content: String,
    pub event_type: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ResponseDone {
    pub conversation_id: String,
    pub full_text: String,
}

/// Live tool-use activity (a tool starting or its result arriving) for real-time progress.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ResponseTool {
    pub conversation_id: String,
    pub tool_use_id: String,
    /// "start" when a tool is invoked, "result" when its output arrives.
    pub kind: String,
    pub name: Option<String>,
    /// Raw tool `input` as a JSON string (present on "start").
    pub input: Option<String>,
    /// Tool result text (present on "result").
    pub content: Option<String>,
    pub is_error: bool,
}

/// One completed tool step of an interrupted turn, reported by the UI when the
/// user resumes it (B2 一键继续). Mirrors `engine::builtin::ContinuedTool`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ContinuedToolPayload {
    pub id: String,
    pub name: String,
    /// Raw tool `input` as a JSON string (absent → `{}`).
    pub input: Option<String>,
    /// Tool result text (absent → empty).
    pub result: Option<String>,
    pub is_error: bool,
}

impl From<&ContinuedToolPayload> for ContinuedTool {
    fn from(p: &ContinuedToolPayload) -> Self {
        ContinuedTool {
            id: p.id.clone(),
            name: p.name.clone(),
            input: p.input.clone(),
            result: p.result.clone(),
            is_error: p.is_error,
        }
    }
}

/// One message of the conversation history the UI reports on send / retry /
/// continue (story S「重启后上下文续上」), assembled from the in-memory message
/// list. The backend uses it ONLY when its transcript holds nothing (process
/// restart) — sending it on every invoke is safe: warm paths ignore it. This
/// is a per-invoke parameter; the history.jsonl file format is untouched.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HistoryMessagePayload {
    /// "user" | "assistant"; other roles are skipped by the backend's assembly.
    pub role: String,
    #[serde(default)]
    pub content: String,
    /// Completed tool steps of an assistant bubble (same shape as the B2
    /// continue's report — dangling/in-flight steps are left out).
    #[serde(default)]
    pub tools: Vec<ContinuedToolPayload>,
}

impl From<&HistoryMessagePayload> for HistoryMessage {
    fn from(p: &HistoryMessagePayload) -> Self {
        HistoryMessage {
            role: p.role.clone(),
            content: p.content.clone(),
            tools: p.tools.iter().map(ContinuedTool::from).collect(),
        }
    }
}

/// Token / cost usage for a stage. `kind` = "turn" (per assistant message, accumulate for a
/// live total) or "final" (authoritative totals + cost/duration/turns from the result event).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ResponseUsage {
    pub conversation_id: String,
    pub kind: String,
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub cache_read_tokens: u64,
    pub cache_creation_tokens: u64,
    pub cost_usd: Option<f64>,
    pub duration_ms: Option<u64>,
    pub num_turns: Option<u64>,
    pub model: Option<String>,
    pub stop_reason: Option<String>,
}

/// A failed turn, reported to the UI. `error` is one line as the backend words
/// it; `kind` / `status` / `detail` describe a failed model request
/// (`engine::builtin::ApiFailure`) so the UI can word it in the user's language.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct ResponseError {
    pub conversation_id: String,
    pub error: String,
    /// "http" | "network" | "timeout" | "interrupted" | "other". Absent for
    /// errors that are not a failed model request.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    /// HTTP status of a non-2xx model reply.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub status: Option<u16>,
    /// The model endpoint's own wording. Never contains the API key.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub detail: Option<String>,
    /// Why a rejected gateway key could not be swapped for a fresh one.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub renew_error: Option<String>,
}

impl ResponseError {
    fn new(conversation_id: &str, error: impl Into<String>) -> Self {
        Self {
            conversation_id: conversation_id.to_string(),
            error: error.into(),
            ..Self::default()
        }
    }
}

/// A chunk of the model's private reasoning (extended thinking) text.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ResponseThinkingText {
    pub conversation_id: String,
    pub content: String,
}

// ---------------------------------------------------------------------------
// Scheduled tasks
// ---------------------------------------------------------------------------

/// A user-chosen schedule preset. Tagged so the frontend can build the literal
/// `{ type: "daily_time", hour, minute }` shape directly.
/// Fields are authored in the user's LOCAL time.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ScheduleSpec {
    /// Daily at HH:MM (24h, local).
    DailyTime { hour: u32, minute: u32 },
    /// Every N minutes.
    EveryNMinutes { minutes: u32 },
    /// Every N hours.
    EveryNHours { hours: u32 },
    /// Weekdays (Mon–Fri) at HH:MM.
    WeekdaysTime { hour: u32, minute: u32 },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ScheduledTask {
    pub id: String,
    pub name: String,
    /// Workspace folder path (WorkspaceState.path). Used as the builtin agent's working directory.
    pub workspace: String,
    pub prompt: String,
    pub schedule: ScheduleSpec,
    pub enabled: bool,
    /// Engine to use for this task. Defaults to "builtin".
    #[serde(default = "default_task_engine")]
    pub engine: String,
    /// ISO-8601 (UTC) of the run we are currently waiting for. None when disabled.
    #[serde(default)]
    pub next_run: Option<String>,
    /// ISO-8601 (UTC) of the last successful fire, for display.
    #[serde(default)]
    pub last_run: Option<String>,
}

/// A completed (or failed) scheduled-task execution, persisted as the durable
/// "full AI execution record". The Rust `Conversation` struct intentionally does
/// not carry messages, so the result needs its own home on disk.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TaskRunRecord {
    /// Same id as the conversation_id used to run the task.
    pub id: String,
    pub task_id: String,
    pub task_name: String,
    pub workspace: String,
    pub prompt: String,
    /// Final assistant text (empty on error).
    pub result: String,
    /// "ok" | "error"
    pub status: String,
    /// ISO-8601 (UTC)
    pub started_at: String,
    /// ISO-8601 (UTC)
    pub finished_at: String,
}

fn default_task_engine() -> String {
    "builtin".to_string()
}

// ---------------------------------------------------------------------------
// Application state
// ---------------------------------------------------------------------------

pub struct AppState {
    /// conversation_id → engine binding + per-conversation model override.
    conversation_engines: ConversationEngineMap,
    /// The working directory the agent sessions run in.
    workspace: Arc<Mutex<Option<String>>>,
    /// Builtin engine sessions (in-process agent loop)
    builtin_sessions: BuiltinSessionMap,
    /// Cancellation token of the in-flight builtin chat turn, keyed by
    /// conversation id. `send_message` publishes its token under the session
    /// map lock and removes it when the turn ends; `stop_generation` cancels
    /// through this map only, so it never queues behind the session map lock —
    /// which `send_message` holds for the whole turn.
    builtin_cancel_tokens: Arc<Mutex<HashMap<String, CancellationToken>>>,
}

// ---------------------------------------------------------------------------
// Agent event emission (engine-agnostic)
// ---------------------------------------------------------------------------

const MAX_TOOL_RESULT_CHARS: usize = engine::MAX_TOOL_RESULT_CHARS;

fn truncate_for_ui(text: &str, max: usize) -> String {
    engine::truncate_text(text, max)
}

fn usage_is_empty(u: &engine::UsageInfo) -> bool {
    u.input_tokens == 0
        && u.output_tokens == 0
        && u.cache_read_tokens == 0
        && u.cache_creation_tokens == 0
        && u.cost_usd.is_none()
        && u.duration_ms.is_none()
        && u.num_turns.is_none()
}

fn emit_agent_events(app: &AppHandle, conversation_id: &str, events: &[NormalizedEvent]) {
    for evt in events {
        if let Some(text) = evt.streaming_text() {
            let event_type = evt
                .streaming_text_event_type()
                .unwrap_or("delta")
                .to_string();
            let _ = app.emit(
                "agent-response",
                ResponseChunk {
                    conversation_id: conversation_id.to_string(),
                    content: text,
                    event_type,
                },
            );
        }

        if let Some(thinking) = evt.streaming_thinking() {
            let _ = app.emit(
                "agent-thinking-text",
                ResponseThinkingText {
                    conversation_id: conversation_id.to_string(),
                    content: thinking,
                },
            );
        }

        if let Some(te) = evt.tool_event() {
            let (kind, name, input, content, is_error) = match &te.kind {
                engine::ToolEventKind::Start { name, input } => {
                    ("start", name.clone(), input.clone(), None, false)
                }
                engine::ToolEventKind::Result { content, is_error } => {
                    let truncated = content
                        .as_ref()
                        .map(|c| truncate_for_ui(c, MAX_TOOL_RESULT_CHARS));
                    ("result", None, None, truncated, *is_error)
                }
            };
            let _ = app.emit(
                "agent-tool",
                ResponseTool {
                    conversation_id: conversation_id.to_string(),
                    tool_use_id: te.id.clone(),
                    kind: kind.to_string(),
                    name,
                    input,
                    content,
                    is_error,
                },
            );
        }

        if let Some(u) = evt.usage() {
            if u.kind == "turn" && usage_is_empty(u) {
                continue;
            }
            let _ = app.emit(
                "agent-usage",
                ResponseUsage {
                    conversation_id: conversation_id.to_string(),
                    kind: u.kind.to_string(),
                    input_tokens: u.input_tokens,
                    output_tokens: u.output_tokens,
                    cache_read_tokens: u.cache_read_tokens,
                    cache_creation_tokens: u.cache_creation_tokens,
                    cost_usd: u.cost_usd,
                    duration_ms: u.duration_ms,
                    num_turns: u.num_turns,
                    model: u.model.clone(),
                    stop_reason: u.stop_reason.clone(),
                },
            );
        }

        if let NormalizedEvent::Error { message } = evt {
            let _ = app.emit("agent-error", ResponseError::new(conversation_id, message));
        }

        if let NormalizedEvent::ApiError {
            failure,
            renew_error,
        } = evt
        {
            let _ = app.emit(
                "agent-error",
                ResponseError {
                    conversation_id: conversation_id.to_string(),
                    error: failure.summary(),
                    kind: Some(failure.kind.label().to_string()),
                    status: failure.status,
                    detail: failure.detail.clone(),
                    renew_error: renew_error.clone(),
                },
            );
        }
    }
}

// ---------------------------------------------------------------------------
// Tauri commands
// ---------------------------------------------------------------------------

#[tauri::command]
#[allow(clippy::too_many_arguments)]
async fn send_message(
    message: String,
    conversation_id: String,
    engine: Option<String>,
    model: Option<String>,
    images: Option<Vec<String>>,
    history: Option<Vec<HistoryMessagePayload>>,
    app: AppHandle,
    state: tauri::State<'_, AppState>,
) -> Result<Option<String>, String> {
    let engine_id = match engine.as_deref() {
        Some(e) => normalize_engine_id(e).map_err(|e| e.to_string())?,
        None => {
            if let Some(existing) =
                conversation_engine_id(&state.conversation_engines, &conversation_id).await
            {
                normalize_engine_id(&existing).map_err(|e| e.to_string())?
            } else {
                "builtin"
            }
        }
    };

    bind_conversation_engine(&state.conversation_engines, &conversation_id, engine_id).await;
    set_conversation_model(&state.conversation_engines, &conversation_id, model.clone()).await;

    log::info!(
        "[send_message] start: conv_id={}, engine={}, model={:?}, msg_len={}",
        conversation_id,
        engine_id,
        model,
        message.len()
    );

    let workspace = state.workspace.lock().await.clone();
    let images_owned = images.unwrap_or_default();

    // --- Builtin engine path ---
    if engine_id == "builtin" {
        // One snapshot for key + base URL + model: the user's own configuration
        // when any of it is set, else the gateway key claimed on first launch.
        let mut config = engine::builtin::resolve_config();
        if config.api_key.is_empty() && config.source == engine::builtin::ModelSource::Missing {
            // Not claimed yet (first launch while offline). The UI normally
            // does this before sending; a failed attempt cools down, so this
            // second chance stays cheap.
            pixie_gateway::ensure_key(&app, false).await;
            config = engine::builtin::resolve_config();
        }
        if config.api_key.is_empty() {
            return Err(config.not_configured_error());
        }

        let builtin_sessions = state.builtin_sessions.clone();
        let mut sessions = builtin_sessions.lock().await;

        let needs_create = !sessions.contains_key(&conversation_id);
        if needs_create {
            let cwd = workspace.clone().unwrap_or_else(|| {
                get_data_dir(&app)
                    .map(|p| p.to_string_lossy().into_owned())
                    .unwrap_or_else(|_| ".".to_string())
            });
            let session = BuiltinSession::new(model.as_deref(), None, &cwd, &config);
            sessions.insert(conversation_id.clone(), session);
        }

        let session = sessions.get_mut(&conversation_id).unwrap();
        // Apply what is in effect now — a custom ↔ automatic switch, a renewed
        // gateway key, a changed per-conversation model — to this conversation.
        session.refresh_config(model.as_deref());
        // Story S: a transcript that holds nothing of its own (a cold session
        // after a process restart, or one fully rolled back after a failed
        // turn) is seeded from the UI-reported history, so the request carries
        // the conversation's past. A non-empty transcript is the authority —
        // the warm path ignores the report (unchanged behavior). Assembly
        // never fails the send: unusable entries are skipped and logged.
        if let Some(history) = history.as_deref() {
            let report: Vec<HistoryMessage> = history.iter().map(HistoryMessage::from).collect();
            let seeded = session.seed_history_if_empty(&report);
            if seeded > 0 {
                log::info!(
                    "[send_message] seeded {} transcript messages from UI history",
                    seeded
                );
            }
        }
        let app_h = app.clone();
        let conv_c = conversation_id.clone();

        // Publish the cancellation token while still holding the session-map
        // lock: turns for one conversation are serialized by that lock, so the
        // entry cannot be overwritten by a newer turn before this one ends,
        // and the plain remove below can never delete a newer run's token.
        // `stop_generation` cancels through that registry without touching the
        // session map — this lock is held until the turn ends.
        let cancel_token = CancellationToken::new();
        state
            .builtin_cancel_tokens
            .lock()
            .await
            .insert(conversation_id.clone(), cancel_token.clone());

        let result = session
            .run_turn_with_cancel_token(&message, &images_owned, cancel_token, |evt| {
                emit_agent_events(&app_h, &conv_c, &[evt]);
            })
            .await;

        // Deregister while still holding the session-map lock (see above). The
        // session itself stays in the map — a stopped turn counts as a normal
        // completion and its partial reply remains part of the transcript.
        state
            .builtin_cancel_tokens
            .lock()
            .await
            .remove(&conversation_id);

        drop(sessions);

        match result {
            Ok((final_text, had_error)) => {
                log::info!(
                    "[send_message] builtin done, total_len={}, had_error={}",
                    final_text.len(),
                    had_error
                );
                if !had_error {
                    let _ = app.emit(
                        "agent-done",
                        ResponseDone {
                            conversation_id: conversation_id.clone(),
                            full_text: final_text.clone(),
                        },
                    );
                    // Return the full text as the command result so Android
                    // (where emit push may not work in dev mode) can still
                    // display the response.
                    return Ok(Some(final_text));
                }
                // Error turn — still return what we have so the user sees it.
                return Ok(Some(final_text));
            }
            Err(e) => {
                log::error!("[send_message] builtin error: {}", e);
                let _ = app.emit(
                    "agent-error",
                    ResponseError::new(&conversation_id, e.to_string()),
                );
                return Err(e.to_string());
            }
        }
    }

    Ok(None)
}

/// Resume an interrupted or failed turn in place (B2 一键继续). The UI reports
/// the turn's original prompt, the reply text that had already streamed
/// (`prefix`), and the tool steps that had finished; the backend rebuilds the
/// request context so the model continues where it broke off, and the reply
/// streams back as the continuation only — the UI appends it to the same
/// bubble. Events and lifecycle (cancel registry, agent-done/agent-error) are
/// the same as `send_message`.
// history 入参整体装配重启前的转录，参数数超 clippy::too_many_arguments 上限（行为不变，仅注解放行）。
#[allow(clippy::too_many_arguments)]
#[tauri::command]
async fn continue_message(
    conversation_id: String,
    prompt: String,
    prefix: String,
    tools: Option<Vec<ContinuedToolPayload>>,
    history: Option<Vec<HistoryMessagePayload>>,
    model: Option<String>,
    app: AppHandle,
    state: tauri::State<'_, AppState>,
) -> Result<Option<String>, String> {
    // Continuing is a builtin-engine concept (its transcript lives here, in
    // the session map); an external-CLI conversation cannot resume in place.
    let engine_id =
        match conversation_engine_id(&state.conversation_engines, &conversation_id).await {
            Some(e) => e,
            None => "builtin".to_string(),
        };
    if engine_id != "builtin" {
        return Err(format!(
            "continue is not supported for the '{}' engine",
            engine_id
        ));
    }

    let tools = tools.unwrap_or_default();

    log::info!(
        "[continue_message] start: conv_id={}, prefix_len={}, tools={}",
        conversation_id,
        prefix.len(),
        tools.len()
    );

    let workspace = state.workspace.lock().await.clone();

    // One snapshot for key + base URL + model — same as `send_message`.
    let mut config = engine::builtin::resolve_config();
    if config.api_key.is_empty() && config.source == engine::builtin::ModelSource::Missing {
        pixie_gateway::ensure_key(&app, false).await;
        config = engine::builtin::resolve_config();
    }
    if config.api_key.is_empty() {
        return Err(config.not_configured_error());
    }

    let builtin_sessions = state.builtin_sessions.clone();
    let mut sessions = builtin_sessions.lock().await;

    // A missing session (process restart, cleared map) is created cold: the
    // seed builder then reconstructs the turn from what the UI reports. The
    // UI-reported conversation history (story S) goes along: run_turn_continue
    // seeds it into the empty transcript (and rolls it back on failure, so a
    // retry re-seeds from the fresh report).
    if !sessions.contains_key(&conversation_id) {
        let cwd = workspace.clone().unwrap_or_else(|| {
            get_data_dir(&app)
                .map(|p| p.to_string_lossy().into_owned())
                .unwrap_or_else(|_| ".".to_string())
        });
        let session = BuiltinSession::new(model.as_deref(), None, &cwd, &config);
        sessions.insert(conversation_id.clone(), session);
    }

    let session = sessions.get_mut(&conversation_id).unwrap();
    session.refresh_config(model.as_deref());
    let app_h = app.clone();
    let conv_c = conversation_id.clone();

    // Same token lifecycle as `send_message` (see the notes there): published
    // under the session-map lock, removed before it is dropped.
    let cancel_token = CancellationToken::new();
    state
        .builtin_cancel_tokens
        .lock()
        .await
        .insert(conversation_id.clone(), cancel_token.clone());

    let continued: Vec<ContinuedTool> = tools.iter().map(ContinuedTool::from).collect();
    let history_report: Vec<HistoryMessage> = history
        .unwrap_or_default()
        .iter()
        .map(HistoryMessage::from)
        .collect();
    let result = session
        .run_turn_continue(
            &prompt,
            &prefix,
            &continued,
            &history_report,
            cancel_token,
            |evt| {
                emit_agent_events(&app_h, &conv_c, &[evt]);
            },
        )
        .await;

    state
        .builtin_cancel_tokens
        .lock()
        .await
        .remove(&conversation_id);

    drop(sessions);

    match result {
        Ok((final_text, had_error)) => {
            log::info!(
                "[continue_message] builtin done, cont_len={}, had_error={}",
                final_text.len(),
                had_error
            );
            if !had_error {
                let _ = app.emit(
                    "agent-done",
                    ResponseDone {
                        conversation_id: conversation_id.clone(),
                        full_text: final_text.clone(),
                    },
                );
            }
            // Error turn — still return what we have so the user sees it.
            Ok(Some(final_text))
        }
        Err(e) => {
            log::error!("[continue_message] builtin error: {}", e);
            let _ = app.emit(
                "agent-error",
                ResponseError::new(&conversation_id, e.to_string()),
            );
            Err(e.to_string())
        }
    }
}

#[tauri::command]
fn read_file_content(path: String) -> Result<String, String> {
    let content =
        std::fs::read_to_string(&path).map_err(|e| format!("Failed to read file: {}", e))?;
    if content.len() > 500_000 {
        Ok(content[..500_000].to_string() + "\n\n... (truncated)")
    } else {
        Ok(content)
    }
}

#[tauri::command]
async fn get_default_workspace_path(app: AppHandle) -> Result<String, String> {
    // A user-configured override (from an earlier install) wins, so existing
    // conversations and files keep working; it is never shown in the UI.
    if let Some(custom) = load_default_workspace_override(&app) {
        let dir = std::path::Path::new(&custom);
        std::fs::create_dir_all(dir)
            .map_err(|e| format!("failed to create default workspace '{custom}': {e}"))?;
        return Ok(custom);
    }
    // Fresh installs work in the app data dir — created silently, nothing to
    // pick and no path ever shown.
    let dir = get_data_dir(&app)?;
    let _ = std::fs::create_dir_all(&dir);
    Ok(dir.to_string_lossy().to_string())
}

#[tauri::command]
async fn set_active_workspace(
    path: String,
    state: tauri::State<'_, AppState>,
) -> Result<(), String> {
    let mut workspace = state.workspace.lock().await;
    *workspace = Some(path);
    Ok(())
}

#[tauri::command]
async fn set_engine_model_config(
    engine: String,
    config: HashMap<String, String>,
    app: AppHandle,
) -> Result<(), String> {
    engine::set_engine_model_config(&engine, config);
    if engine == "builtin" {
        // Story E: the model picker follows the catalog, so a saved model
        // configuration refreshes it at once — the cached catalog is dropped
        // and the picker is told to ask again — without restarting the engine
        // or the app.
        engine::builtin::invalidate_model_catalog();
        let _ = app.emit("pixie-model-config-changed", engine);
    }
    Ok(())
}

/// Called by the frontend when the user changes the per-conversation model
/// override in the InputBar dropdown. Updates the backend model state and
/// kills any existing persistent session so the next `send_message` will
/// respawn it with the new model.
#[tauri::command]
async fn update_conversation_model(
    conversation_id: String,
    model: Option<String>,
    engine: Option<String>,
    state: tauri::State<'_, AppState>,
) -> Result<(), String> {
    let engine_id = match engine.as_deref() {
        Some(e) => engine::normalize_engine_id(e).map_err(|e| e.to_string())?,
        None => &conversation_engine_id(&state.conversation_engines, &conversation_id)
            .await
            .unwrap_or_else(|| "builtin".to_string()),
    };

    // Update the engine binding first (ensures entry exists).
    bind_conversation_engine(&state.conversation_engines, &conversation_id, engine_id).await;

    // Store the model override.
    engine::set_conversation_model(&state.conversation_engines, &conversation_id, model.clone())
        .await;

    log::info!(
        "[set_conversation_model] conv_id={}, engine={}, model={:?}",
        conversation_id,
        engine_id,
        model
    );

    Ok(())
}

#[tauri::command]
async fn stop_generation(
    conversation_id: String,
    state: tauri::State<'_, AppState>,
) -> Result<(), String> {
    // Builtin engine: cancel the in-process agent loop for this conversation.
    // The token comes from the side registry, so this never queues behind the
    // session-map lock — which `send_message` holds for the whole turn. The
    // old code locked that same map here and could therefore only run once the
    // turn had finished anyway: the stop button looked dead while the SSE
    // stream ran on and wrote the full answer back (the "fake stop" defect).
    let token = state
        .builtin_cancel_tokens
        .lock()
        .await
        .remove(&conversation_id);
    match token {
        Some(token) => {
            log::info!(
                "[stop_generation] cancelling builtin turn for conv {}",
                conversation_id
            );
            // Cancelling makes pixie-pi stop between SSE chunks and drop the
            // response, which closes the HTTP connection; the loop returns
            // promptly and releases the session-map lock with it. The session
            // itself stays — a manual stop counts as a normal completion, so
            // the partial reply remains in the transcript for the next turn.
            token.cancel();
        }
        None => {
            // Nothing running for this conversation (already finished, or a
            // second press): a no-op, not an error.
            log::info!(
                "[stop_generation] no builtin turn running for conv {}",
                conversation_id
            );
        }
    }
    Ok(())
}

/// Open a native multi-file picker (works on Android via tauri-plugin-dialog).
#[tauri::command]
async fn pick_files(app: AppHandle) -> Result<Option<Vec<String>>, String> {
    use tauri_plugin_dialog::DialogExt;
    let files = app.dialog().file().blocking_pick_files();
    Ok(files.map(|paths| paths.iter().map(|p| p.to_string()).collect()))
}

/// Persist a pasted screenshot/image to disk and return its absolute path.
///
/// The webview can only hand us clipboard image data as bytes over IPC; to keep
/// that compact the frontend base64-encodes the Blob. We decode here, write it
/// under `<data_dir>/pasted-images/`, and hand the path back so the composer can
/// stage it as an attachment (→ `@mention`) exactly like a dragged-in file.
/// The path lives outside the workspace, so it is sent as an absolute `@mention`
/// (engines run with permissions bypassed, so reading it is allowed).
#[tauri::command]
async fn save_pasted_image(app: AppHandle, data: String, ext: String) -> Result<String, String> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    let bytes = STANDARD
        .decode(data.as_bytes())
        .map_err(|e| format!("Invalid base64 image data: {e}"))?;
    if bytes.is_empty() {
        return Err("Empty image data".to_string());
    }
    let dir = get_data_dir(&app)?.join("pasted-images");
    fs::create_dir_all(&dir).map_err(|e| format!("Failed to create pasted-images dir: {e}"))?;
    // Monotonic-enough filename: no Math.random on the JS side either, and this
    // single millisecond is unique enough for human paste cadence.
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|e| format!("System clock error: {e}"))?
        .as_millis();
    let safe_ext = {
        let e = ext.trim().trim_start_matches('.').to_lowercase();
        if e.is_empty() {
            "png".to_string()
        } else {
            e
        }
    };
    let path = dir.join(format!("pasted-{now}.{safe_ext}"));
    fs::write(&path, &bytes).map_err(|e| format!("Failed to write pasted image: {e}"))?;
    Ok(path.to_string_lossy().to_string())
}

/// Persist a user-selected file (from the Android file picker / webview
/// `<input type=file>`) to disk and return its absolute path.
///
/// On Android, `tauri-plugin-dialog`'s `pick_files` returns `content://`
/// URIs that the agent's `read` tool cannot open with `std::fs` (they are
/// SAF virtual URIs, not real filesystem paths). To make uploaded files
/// readable by the agent, the frontend instead uses a hidden `<input
/// type=file>`, reads the chosen File as base64, and ships it here. We decode
/// and write it under `<data_dir>/uploads/` (preserving the original
/// filename when safe) and return the real absolute path, which is then
/// staged as an attachment / `@mention` exactly like a pasted image.
#[tauri::command]
async fn save_uploaded_file(
    app: AppHandle,
    data: String,
    filename: String,
) -> Result<String, String> {
    use base64::{engine::general_purpose::STANDARD, Engine};
    let bytes = STANDARD
        .decode(data.as_bytes())
        .map_err(|e| format!("Invalid base64 file data: {e}"))?;
    if bytes.is_empty() {
        return Err("Empty file data".to_string());
    }
    let dir = get_data_dir(&app)?.join("uploads");
    fs::create_dir_all(&dir).map_err(|e| format!("Failed to create uploads dir: {e}"))?;

    // Sanitize the client-supplied filename: keep the base name, strip path
    // separators, drop anything not alphanumeric/`-_.` so it can't escape the
    // uploads dir or overwrite system files. A leading dot is allowed so
    // dotfiles (e.g. `.env`) keep their name.
    let safe_name = {
        let raw = filename.trim();
        let stem = raw.rsplit(['/', '\\']).next().unwrap_or("");
        let cleaned: String = stem
            .chars()
            .filter(|c| c.is_alphanumeric() || matches!(c, '-' | '_' | '.'))
            .collect();
        if cleaned.is_empty() || cleaned == "." || cleaned == ".." {
            "upload.bin".to_string()
        } else {
            cleaned
        }
    };

    // Monotonic suffix avoids collisions when the same filename is uploaded
    // twice — we never want to clobber a previously-staged attachment.
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|e| format!("System clock error: {e}"))?
        .as_millis();
    let path = dir.join(format!("{now}-{safe_name}"));
    fs::write(&path, &bytes).map_err(|e| format!("Failed to write uploaded file: {e}"))?;
    Ok(path.to_string_lossy().to_string())
}

/// Load `config.json`, or `None` when the file does not exist yet (first run).
#[tauri::command]
async fn load_app_config(app: AppHandle) -> Result<Option<AppConfig>, String> {
    let file = get_data_dir(&app)?.join("config.json");
    if !file.exists() {
        return Ok(None);
    }
    let content =
        fs::read_to_string(&file).map_err(|e| format!("Failed to read config.json: {e}"))?;
    // Tolerate a corrupted/partial file by falling back to defaults rather than
    // bricking the app on a bad read.
    let config: AppConfig = serde_json::from_str(&content).unwrap_or_default();
    Ok(Some(config))
}

/// Persist the full app config to `config.json` atomically.
#[tauri::command]
async fn save_app_config(config: AppConfig, app: AppHandle) -> Result<(), String> {
    let data_dir = get_data_dir(&app)?;
    fs::create_dir_all(&data_dir).map_err(|e| format!("Failed to create data directory: {e}"))?;
    let json = serde_json::to_string_pretty(&config)
        .map_err(|e| format!("Failed to serialize config: {e}"))?;
    atomic_write(&data_dir.join("config.json"), &json)
}

/// Fire-and-forget: summarize a conversation and write an Obsidian note.
/// Returns immediately after spawning a background task; errors are logged,
/// never surfaced to the caller.
#[tauri::command]
#[allow(clippy::too_many_arguments)]
async fn summarize_conversation(
    app: AppHandle,
    conversation_id: String,
    workspace_path: Option<String>,
    title: Option<String>,
    vault_path: Option<String>,
    engine: Option<String>,
    transcript: String,
    force_overwrite: Option<bool>,
) -> Result<(), String> {
    // Resolve vault path to an absolute directory before passing to summarizer.
    let resolved_vault = match vault_path.as_deref() {
        Some(p) if !p.trim().is_empty() => p.to_string(),
        _ => get_data_dir(&app)?
            .join("kb")
            .to_string_lossy()
            .into_owned(),
    };
    let input = summarizer::SummarizeInput {
        conversation_id,
        vault_path: Some(resolved_vault),
        workspace_path,
        title_hint: title.unwrap_or_default(),
        engine,
        transcript,
        force_overwrite: force_overwrite.unwrap_or(false),
    };
    tokio::spawn(async move {
        if let Err(e) = summarizer::summarize_with_guard(input).await {
            log::error!("[summarize] top-level: {e:#}");
        }
    });
    Ok(())
}

/// Search the conversation-note archive with a BM25 query. Returns ranked results.
#[tauri::command]
async fn search_kb(
    app: AppHandle,
    query: String,
    vault_path: Option<String>,
) -> Result<Vec<search::index::SearchResult>, String> {
    let vault = match vault_path.as_deref() {
        Some(p) if !p.trim().is_empty() => PathBuf::from(p),
        _ => get_data_dir(&app)?.join("kb"),
    };
    search::search(&query, &vault, 10)
        .await
        .map_err(|e| e.to_string())
}

/// Ensure the note-archive directory has `.obsidian/` metadata so external
/// markdown tools recognize it as a vault. Idempotent — safe to call multiple
/// times; creates `app.json` and `appearance.json` only when missing.
pub(crate) fn ensure_obsidian_vault(vault_path: &str) -> Result<(), String> {
    let vault = PathBuf::from(vault_path);
    let obsidian_dir = vault.join(".obsidian");
    fs::create_dir_all(&obsidian_dir).map_err(|e| format!("Cannot create .obsidian: {e}"))?;

    let vault_name = vault
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| "Pixie".to_string());

    let app_json = obsidian_dir.join("app.json");
    if !app_json.exists() {
        fs::write(&app_json, format!("{{\"vaultName\":\"{vault_name}\"}}"))
            .map_err(|e| format!("Cannot write app.json: {e}"))?;
    }
    let appearance_json = obsidian_dir.join("appearance.json");
    if !appearance_json.exists() {
        fs::write(&appearance_json, "{}").ok();
    }
    Ok(())
}

/// Decode raw `history.jsonl` bytes. A torn write (故事 H 的周期写盘抬高触发
/// 概率) can leave invalid UTF-8 in the file; `fs::read_to_string` rejected the
/// whole file over the first bad byte, silently voiding ALL history (S4 缺陷①).
/// Lossy-convert instead: illegal bytes become U+FFFD, so only the lines the
/// corruption touched parse badly (or carry a replacement char). The warning
/// carries no line content — history lines are user conversation data
/// (产品日志纪律：日志只带行号和类别).
fn history_content_from_bytes(bytes: &[u8]) -> String {
    match std::str::from_utf8(bytes) {
        Ok(s) => s.to_string(),
        Err(_) => {
            log::warn!(
                "[load_history] history.jsonl held invalid UTF-8; illegal bytes replaced, affected lines will be skipped"
            );
            String::from_utf8_lossy(bytes).into_owned()
        }
    }
}

/// Whether a parsed conversation object has the shape the UI needs. Loose by
/// design: only what breaks identity or rendering is required (`messages` must
/// be an array, `id` must be a non-empty string). `engine` is defaulted by the
/// frontend and `title`/`createdAt` degrade to display-only, so requiring them
/// would drop sessions that used to load fine (S4 缺陷②).
fn history_conversation_shape_ok(conversation: &serde_json::Value) -> bool {
    let Some(messages) = conversation.get("messages") else {
        return false;
    };
    if !messages.is_array() {
        return false;
    }
    match conversation.get("id") {
        Some(serde_json::Value::String(id)) => !id.is_empty(),
        _ => false,
    }
}

/// Parse the decoded history file into entries, one JSON line per conversation.
/// A line that fails to parse, or whose conversation has the wrong shape, is
/// dropped with a warning — a single bad line must never take down the rest of
/// the file (S4). Warnings carry the line number and category only; never the
/// line content, which is user conversation data.
fn parse_history_content(content: &str) -> Vec<HistoryEntry> {
    let mut entries = Vec::new();
    for (idx, line) in content.lines().enumerate() {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        let entry = match serde_json::from_str::<HistoryEntry>(line) {
            Ok(entry) => entry,
            Err(_) => {
                log::warn!("[load_history] line {} skipped: invalid-json", idx + 1);
                continue;
            }
        };
        if !history_conversation_shape_ok(&entry.conversation) {
            log::warn!("[load_history] line {} dropped: shape", idx + 1);
            continue;
        }
        entries.push(entry);
    }
    entries
}

/// Load every conversation from `history.jsonl` (one entry per line). Corrupt
/// lines are dropped with a warning so neither a single bad line nor torn
/// bytes in the file (S4) can prevent startup or void the whole history.
/// A read error (I/O, not content) still fails the whole call.
#[tauri::command]
async fn load_history(app: AppHandle) -> Result<Vec<HistoryEntry>, String> {
    let file = get_data_dir(&app)?.join("history.jsonl");
    if !file.exists() {
        return Ok(vec![]);
    }
    let bytes = match fs::read(&file) {
        Ok(bytes) => bytes,
        Err(e) => {
            log::error!("[load_history] read failed: {e}");
            return Err(format!("Failed to read history.jsonl: {e}"));
        }
    };
    Ok(parse_history_content(&history_content_from_bytes(&bytes)))
}

/// Overwrite `history.jsonl` with one JSON line per entry (full snapshot).
/// The frontend coalesces/debounces calls so this receives the latest state.
#[tauri::command]
async fn save_history(entries: Vec<HistoryEntry>, app: AppHandle) -> Result<(), String> {
    let data_dir = get_data_dir(&app)?;
    fs::create_dir_all(&data_dir).map_err(|e| format!("Failed to create data directory: {e}"))?;
    let mut out = String::new();
    for entry in &entries {
        let line = serde_json::to_string(entry)
            .map_err(|e| format!("Failed to serialize history entry: {e}"))?;
        out.push_str(&line);
        out.push('\n');
    }
    atomic_write(&data_dir.join("history.jsonl"), &out)
}

#[tauri::command]
async fn check_engines_available() -> Result<Vec<EngineStatusResponse>, String> {
    Ok(check_all_engines()
        .await
        .into_iter()
        .map(EngineStatusResponse::from)
        .collect())
}

/// Probe one engine's readiness by sending a tiny "ping" turn and classifying
/// the outcome. Cheap-checks the binary first; if absent, returns immediately
/// with `available=false` (no probe). Otherwise this is a real, billable model
/// call, so callers should cache a `Ready` result rather than re-probing freely.
#[tauri::command]
async fn probe_engine(engine: String) -> Result<EngineStatusResponse, String> {
    Ok(engine::probe_engine(&engine).await.into())
}

#[tauri::command]
async fn list_models(
    engine: String,
    refresh: Option<bool>,
) -> Result<Vec<serde_json::Value>, String> {
    log::info!("[list_models] called for engine={engine} refresh={refresh:?}");
    let models = engine::list_models(&engine, refresh.unwrap_or(false)).await;
    log::info!(
        "[list_models] engine={engine} returned {} models",
        models.len()
    );
    Ok(models
        .into_iter()
        .map(|(id, label)| serde_json::json!({ "id": id, "label": label }))
        .collect())
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

fn get_data_dir(app: &AppHandle) -> Result<PathBuf, String> {
    // Use Tauri's path resolver so this resolves on every target — including
    // Android, where the `directories` crate has no backend and returns None.
    app.path()
        .app_data_dir()
        .map_err(|e| format!("Failed to determine app data directory: {e}"))
}

/// Log files older than this are purged at startup (see `cleanup_old_logs`).
const LOG_RETENTION: std::time::Duration = std::time::Duration::from_secs(14 * 24 * 60 * 60);

/// Delete rotated/archived log files older than `LOG_RETENTION` so the log
/// directory can't grow without bound over time and across restarts.
///
/// Only files whose name starts with `prefix` and contains ".log" are touched —
/// this catches the active `pixie.log`, dated rotations (`pixie_<date>.log`),
/// and the `.bak` variants the rotator can leave behind. App data files
/// (config.json, history.jsonl, scheduled_tasks.json, …) never match. The active
/// `<prefix>.log` is always preserved regardless of age.
fn cleanup_old_logs(dir: &std::path::Path, prefix: &str, max_age: std::time::Duration) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    let active = format!("{}.log", prefix);
    let now = std::time::SystemTime::now();
    for entry in entries.flatten() {
        // Bind the OsString first; borrowing the temporary from file_name()
        // directly would dangle at the end of the let-statement.
        let file_name = entry.file_name();
        let Some(name) = file_name.to_str() else {
            continue;
        };
        if !name.starts_with(prefix) || !name.contains(".log") || name == active {
            continue;
        }
        let Some(age) = entry
            .metadata()
            .ok()
            .and_then(|m| m.modified().ok())
            .and_then(|modified| now.duration_since(modified).ok())
        else {
            continue;
        };
        if age > max_age {
            let _ = std::fs::remove_file(entry.path());
        }
    }
}

/// Default conversation-note archive directory: `<data_dir>/kb`.
/// On Android this resolves to the app's private data directory.
pub(crate) fn default_vault_dir() -> PathBuf {
    PathBuf::from("Pixie")
}

/// Atomically replace `path` with `content`: write to a temp file in the SAME
/// directory, then rename over the target. On macOS `fs::rename` is atomic
/// within one volume (the data dir always is), so a crash mid-write leaves the
/// previous file intact instead of a truncated/corrupt one.
pub(crate) fn atomic_write(path: &std::path::Path, content: &str) -> Result<(), String> {
    let dir = path
        .parent()
        .ok_or_else(|| "target path has no parent".to_string())?;
    let file_name = path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| "data".to_string());
    let tmp = dir.join(format!(
        ".{file_name}.{}.{}.tmp",
        std::process::id(),
        uuid::Uuid::new_v4()
    ));
    fs::write(&tmp, content).map_err(|e| format!("Failed to write {}: {e}", tmp.display()))?;
    fs::rename(&tmp, path).map_err(|e| format!("Failed to finalize {}: {e}", path.display()))?;
    Ok(())
}

/// The working-directory override saved by an earlier install (never written
/// anymore — there is no picker — but still honored so existing conversations
/// and files keep working). Stored in `default_workspace.txt`.
fn load_default_workspace_override(app: &AppHandle) -> Option<String> {
    let data_dir = get_data_dir(app).ok()?;
    let raw = fs::read_to_string(data_dir.join("default_workspace.txt")).ok()?;
    let trimmed = raw.trim().to_string();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed)
    }
}

// ---------------------------------------------------------------------------
// Scheduled tasks: validation, scheduling, persistence, execution
// ---------------------------------------------------------------------------

/// In-flight task ids, so the same task is never run twice concurrently even if a
/// run outlasts the scheduler tick interval.
static RUNNING_TASKS: std::sync::OnceLock<Mutex<HashSet<String>>> = std::sync::OnceLock::new();
fn running_tasks() -> &'static Mutex<HashSet<String>> {
    RUNNING_TASKS.get_or_init(|| Mutex::new(HashSet::new()))
}

fn validate_schedule(spec: &ScheduleSpec) -> Result<(), String> {
    match spec {
        ScheduleSpec::DailyTime { hour, minute } | ScheduleSpec::WeekdaysTime { hour, minute } => {
            if *hour > 23 {
                return Err("hour must be 0-23".into());
            }
            if *minute > 59 {
                return Err("minute must be 0-59".into());
            }
        }
        ScheduleSpec::EveryNMinutes { minutes } => {
            if *minutes < 1 {
                return Err("minutes must be >= 1".into());
            }
        }
        ScheduleSpec::EveryNHours { hours } => {
            if *hours < 1 {
                return Err("hours must be >= 1".into());
            }
        }
    }
    Ok(())
}

/// Find the next local HH:MM:00 occurrence strictly after `now_local` whose weekday
/// satisfies `day_ok`. Scans today first, then forward. Returns None if no valid
/// candidate exists within a bounded window (defence against hand-edited invalid JSON).
fn next_local_occurrence<F>(
    now_local: DateTime<Local>,
    hour: u32,
    minute: u32,
    day_ok: F,
) -> Option<DateTime<Local>>
where
    F: Fn(u32) -> bool,
{
    let mut date: NaiveDate = now_local.naive_local().date();
    for _ in 0..8 {
        if let Some(naive) = date.and_hms_opt(hour, minute, 0) {
            if let Some(t) = Local.from_local_datetime(&naive).single() {
                if t > now_local && day_ok(t.weekday().num_days_from_monday()) {
                    return Some(t);
                }
            }
        }
        date = date.succ_opt().unwrap_or(date);
    }
    None
}

/// Compute the next fire instant (as a UTC ISO-8601 string) for a schedule, relative to `now_utc`.
/// Schedule fields are interpreted in the user's LOCAL time.
fn compute_next_run(spec: &ScheduleSpec, now_utc: DateTime<Utc>) -> Option<String> {
    let now_local = now_utc.with_timezone(&Local);
    let next_local = match spec {
        ScheduleSpec::DailyTime { hour, minute } => {
            next_local_occurrence(now_local, *hour, *minute, |_| true)?
        }
        ScheduleSpec::WeekdaysTime { hour, minute } => {
            // Monday=1 .. Friday=5 in num_days_from_monday.
            next_local_occurrence(now_local, *hour, *minute, |wd| (1..=5).contains(&wd))?
        }
        ScheduleSpec::EveryNMinutes { minutes } => {
            now_local + chrono::Duration::minutes((*minutes).max(1) as i64)
        }
        ScheduleSpec::EveryNHours { hours } => {
            now_local + chrono::Duration::hours((*hours).max(1) as i64)
        }
    };
    Some(next_local.with_timezone(&Utc).to_rfc3339())
}

fn load_scheduled_tasks(app: &AppHandle) -> Vec<ScheduledTask> {
    let Ok(data_dir) = get_data_dir(app) else {
        return vec![];
    };
    let path = data_dir.join("scheduled_tasks.json");
    if !path.exists() {
        return vec![];
    }
    fs::read_to_string(&path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn persist_scheduled_tasks(app: &AppHandle, tasks: &[ScheduledTask]) -> Result<(), String> {
    let data_dir = get_data_dir(app)?;
    fs::create_dir_all(&data_dir).map_err(|e| format!("Failed to create data dir: {}", e))?;
    let json = serde_json::to_string_pretty(tasks)
        .map_err(|e| format!("Failed to serialize tasks: {}", e))?;
    atomic_write(&data_dir.join("scheduled_tasks.json"), &json)
        .map_err(|e| format!("Failed to write tasks: {}", e))
}

fn load_task_runs(app: &AppHandle) -> Vec<TaskRunRecord> {
    let Ok(data_dir) = get_data_dir(app) else {
        return vec![];
    };
    let path = data_dir.join("task_runs.json");
    if !path.exists() {
        return vec![];
    }
    fs::read_to_string(&path)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

fn record_task_run(app: &AppHandle, record: TaskRunRecord) {
    let Ok(data_dir) = get_data_dir(app) else {
        return;
    };
    let _ = fs::create_dir_all(&data_dir);
    let path = data_dir.join("task_runs.json");
    let mut runs: Vec<TaskRunRecord> = if path.exists() {
        fs::read_to_string(&path)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default()
    } else {
        vec![]
    };
    // Dedupe by id (replace) then trim to the most recent 500.
    runs.retain(|r| r.id != record.id);
    runs.push(record);
    let keep_from = runs.len().saturating_sub(500);
    runs.drain(0..keep_from);
    if let Ok(json) = serde_json::to_string_pretty(&runs) {
        let _ = atomic_write(&path, &json);
    }
}

/// Run a task's prompt against its workspace headlessly: fire a notification on start,
/// drive a standalone builtin agent session (isolated from interactive chat state), read the
/// full result, record it, fire a completion notification, and emit a `task-run-complete`
/// event so an open window can refresh. Does NOT advance the schedule (the scheduler loop
/// does that before spawning, and manual run-now must not advance).
async fn run_builtin_task_headless(
    app: AppHandle,
    task: ScheduledTask,
    conversation_id: String,
    started: DateTime<Utc>,
    title: String,
) {
    use tauri_plugin_notification::NotificationExt;

    // Same resolution as interactive chat: the user's own configuration, else
    // the gateway key.
    let mut config = engine::builtin::resolve_config();
    if config.api_key.is_empty() && config.source == engine::builtin::ModelSource::Missing {
        // A task can fire before the UI ever claimed a key (or while it was
        // offline). Non-forced: a recent failure is still cooling down.
        pixie_gateway::ensure_key(&app, false).await;
        config = engine::builtin::resolve_config();
    }
    if config.api_key.is_empty() {
        let error = config.not_configured_error();
        let _ = app
            .notification()
            .builder()
            .title(&title)
            .body(&error)
            .show();
        record_task_run(
            &app,
            TaskRunRecord {
                id: conversation_id.clone(),
                task_id: task.id.clone(),
                task_name: task.name.clone(),
                workspace: task.workspace.clone(),
                prompt: task.prompt.clone(),
                result: String::new(),
                status: "error".into(),
                started_at: started.to_rfc3339(),
                finished_at: Utc::now().to_rfc3339(),
            },
        );
        let _ = app.emit(
            "task-run-complete",
            serde_json::json!({ "task_id": task.id, "conversation_id": conversation_id, "status": "error" }),
        );
        return;
    }

    let mut session = BuiltinSession::new(None, None, &task.workspace, &config);
    let result = session.run_turn(&task.prompt, &[], |_event| {}).await;
    let finished = Utc::now();

    match result {
        Ok((full_text, had_error)) if !had_error => {
            let preview = if full_text.is_empty() {
                "Completed (no output).".to_string()
            } else {
                full_text.chars().take(160).collect::<String>()
            };
            let _ = app
                .notification()
                .builder()
                .title(&title)
                .body(preview)
                .show();
            record_task_run(
                &app,
                TaskRunRecord {
                    id: conversation_id.clone(),
                    task_id: task.id.clone(),
                    task_name: task.name.clone(),
                    workspace: task.workspace.clone(),
                    prompt: task.prompt.clone(),
                    result: full_text,
                    status: "ok".into(),
                    started_at: started.to_rfc3339(),
                    finished_at: finished.to_rfc3339(),
                },
            );
            let _ = app.emit(
                "task-run-complete",
                serde_json::json!({ "task_id": task.id, "conversation_id": conversation_id, "status": "ok" }),
            );
        }
        Ok((full_text, _)) => {
            let _ = app
                .notification()
                .builder()
                .title(&title)
                .body(
                    session
                        .last_error()
                        .map(|e| format!("Error: {e}"))
                        .unwrap_or_else(|| {
                            "Error: builtin engine returned an error event".to_string()
                        }),
                )
                .show();
            record_task_run(
                &app,
                TaskRunRecord {
                    id: conversation_id.clone(),
                    task_id: task.id.clone(),
                    task_name: task.name.clone(),
                    workspace: task.workspace.clone(),
                    prompt: task.prompt.clone(),
                    result: full_text,
                    status: "error".into(),
                    started_at: started.to_rfc3339(),
                    finished_at: finished.to_rfc3339(),
                },
            );
            let _ = app.emit(
                "task-run-complete",
                serde_json::json!({ "task_id": task.id, "conversation_id": conversation_id, "status": "error" }),
            );
        }
        Err(e) => {
            let message = e.to_string();
            log::error!("[scheduled] builtin error for '{}': {}", task.name, message);
            let _ = app
                .notification()
                .builder()
                .title(&title)
                .body(format!("Error: {}", message))
                .show();
            record_task_run(
                &app,
                TaskRunRecord {
                    id: conversation_id.clone(),
                    task_id: task.id.clone(),
                    task_name: task.name.clone(),
                    workspace: task.workspace.clone(),
                    prompt: task.prompt.clone(),
                    result: String::new(),
                    status: "error".into(),
                    started_at: started.to_rfc3339(),
                    finished_at: finished.to_rfc3339(),
                },
            );
            let _ = app.emit(
                "task-run-complete",
                serde_json::json!({ "task_id": task.id, "conversation_id": conversation_id, "status": "error" }),
            );
        }
    }
}

async fn run_task_headless(app: AppHandle, task: ScheduledTask, conversation_id: String) {
    use tauri_plugin_notification::NotificationExt;

    let started = Utc::now();
    let title = format!("⚡ {}", task.name);

    // Notify: started.
    let _ = app
        .notification()
        .builder()
        .title(&title)
        .body("Running…")
        .show();

    // Guard against a vanished working directory before spawning.
    if !std::path::Path::new(&task.workspace).is_dir() {
        let _ = app
            .notification()
            .builder()
            .title(&title)
            .body("Saved location no longer exists — skipped.")
            .show();
        record_task_run(
            &app,
            TaskRunRecord {
                id: conversation_id.clone(),
                task_id: task.id.clone(),
                task_name: task.name.clone(),
                workspace: task.workspace.clone(),
                prompt: task.prompt.clone(),
                result: String::new(),
                status: "error".into(),
                started_at: started.to_rfc3339(),
                finished_at: Utc::now().to_rfc3339(),
            },
        );
        let _ = app.emit(
            "task-run-complete",
            serde_json::json!({ "task_id": task.id, "conversation_id": conversation_id, "status": "error" }),
        );
        return;
    }

    if task.engine == "builtin" {
        run_builtin_task_headless(app, task, conversation_id, started, title).await;
    }

    // Only the builtin engine is supported on Android; the external CLI
    // spawn_headless path was removed.
}

/// One scheduler tick: find enabled tasks whose next_run is due and fire them.
/// Skips catch-up (a task stale by more than 5 minutes only advances, never fires)
/// and guards against overlapping runs of the same task.
async fn check_and_run_due_tasks(app: &AppHandle) {
    let now = Utc::now();
    let mut tasks = load_scheduled_tasks(app);
    let mut changed = false;

    for task in tasks.iter_mut() {
        if !task.enabled {
            continue;
        }

        // Resolve the pending fire instant, computing it lazily if missing.
        let next: Option<DateTime<Utc>> = task
            .next_run
            .as_ref()
            .and_then(|s| DateTime::parse_from_rfc3339(s).ok())
            .map(|d| d.with_timezone(&Utc))
            .or_else(|| {
                compute_next_run(&task.schedule, now)
                    .and_then(|s| DateTime::parse_from_rfc3339(&s).ok())
                    .map(|d| d.with_timezone(&Utc))
            });

        let Some(next) = next else {
            continue;
        };

        if next > now {
            // Not due yet — keep next_run populated for the panel display.
            if task.next_run.is_none() {
                task.next_run = Some(next.to_rfc3339());
                changed = true;
            }
            continue;
        }

        // Due. If it's stale by more than 5 minutes the app was closed across the
        // scheduled time: advance without firing (skip catch-up).
        let stale = now.signed_duration_since(next);
        if stale.num_minutes() > 5 {
            task.next_run = compute_next_run(&task.schedule, now);
            changed = true;
            continue;
        }

        // Re-entrancy guard: skip if this task is already running.
        {
            let mut running = running_tasks().lock().await;
            if running.contains(&task.id) {
                continue;
            }
            running.insert(task.id.clone());
        }

        // Advance next_run (and mark last_run) BEFORE spawning, persisted before the
        // async run, so a crash or fast re-tick never double-fires.
        task.last_run = Some(now.to_rfc3339());
        task.next_run = compute_next_run(&task.schedule, now);
        changed = true;

        let task_id = task.id.clone();
        let to_run = task.clone();
        let conversation_id = uuid::Uuid::new_v4().to_string();
        let app_for_run = app.clone();
        tauri::async_runtime::spawn(async move {
            run_task_headless(app_for_run, to_run, conversation_id).await;
            running_tasks().lock().await.remove(&task_id);
        });
    }

    if changed {
        if let Err(e) = persist_scheduled_tasks(app, &tasks) {
            log::error!("[scheduler] persist failed: {}", e);
        }
    }
}

#[tauri::command]
async fn list_scheduled_tasks(app: AppHandle) -> Result<Vec<ScheduledTask>, String> {
    Ok(load_scheduled_tasks(&app))
}

#[tauri::command]
async fn create_scheduled_task(
    app: AppHandle,
    mut task: ScheduledTask,
) -> Result<ScheduledTask, String> {
    validate_schedule(&task.schedule)?;
    if task.id.is_empty() {
        task.id = uuid::Uuid::new_v4().to_string();
    }
    task.next_run = if task.enabled {
        compute_next_run(&task.schedule, Utc::now())
    } else {
        None
    };
    task.last_run = None;
    let mut tasks = load_scheduled_tasks(&app);
    tasks.push(task.clone());
    persist_scheduled_tasks(&app, &tasks)?;
    Ok(task)
}

#[tauri::command]
async fn update_scheduled_task(app: AppHandle, mut task: ScheduledTask) -> Result<(), String> {
    validate_schedule(&task.schedule)?;
    task.next_run = if task.enabled {
        compute_next_run(&task.schedule, Utc::now())
    } else {
        None
    };
    let mut tasks = load_scheduled_tasks(&app);
    if let Some(existing) = tasks.iter_mut().find(|t| t.id == task.id) {
        // Preserve last_run across edits.
        task.last_run = existing.last_run.clone();
        *existing = task;
    } else {
        return Err("Task not found".into());
    }
    persist_scheduled_tasks(&app, &tasks)
}

#[tauri::command]
async fn delete_scheduled_task(app: AppHandle, task_id: String) -> Result<(), String> {
    let mut tasks = load_scheduled_tasks(&app);
    tasks.retain(|t| t.id != task_id);
    persist_scheduled_tasks(&app, &tasks)
}

#[tauri::command]
async fn toggle_scheduled_task(
    app: AppHandle,
    task_id: String,
    enabled: bool,
) -> Result<(), String> {
    let mut tasks = load_scheduled_tasks(&app);
    if let Some(t) = tasks.iter_mut().find(|t| t.id == task_id) {
        t.enabled = enabled;
        t.next_run = if enabled {
            compute_next_run(&t.schedule, Utc::now())
        } else {
            None
        };
    } else {
        return Err("Task not found".into());
    }
    persist_scheduled_tasks(&app, &tasks)
}

/// Fire a task immediately (manual "Run now"). Does not advance next_run.
#[tauri::command]
async fn run_scheduled_task_now(app: AppHandle, task_id: String) -> Result<String, String> {
    let tasks = load_scheduled_tasks(&app);
    let task = tasks
        .into_iter()
        .find(|t| t.id == task_id)
        .ok_or_else(|| "Task not found".to_string())?;

    {
        let mut running = running_tasks().lock().await;
        if running.contains(&task_id) {
            return Err("Scheduled task is already running".into());
        }
        running.insert(task_id.clone());
    }

    let conversation_id = uuid::Uuid::new_v4().to_string();
    let app_for_run = app.clone();
    let conv_for_ret = conversation_id.clone();
    let task_id_for_run = task_id.clone();
    tauri::async_runtime::spawn(async move {
        run_task_headless(app_for_run, task, conversation_id).await;
        running_tasks().lock().await.remove(&task_id_for_run);
    });
    Ok(conv_for_ret)
}

#[tauri::command]
async fn list_task_runs(app: AppHandle) -> Result<Vec<TaskRunRecord>, String> {
    Ok(load_task_runs(&app))
}

// ---------------------------------------------------------------------------
// Application entry point
// ---------------------------------------------------------------------------

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let builder = tauri::Builder::default()
        .plugin(tauri_plugin_shell::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_dialog::init());

    builder
        .setup(|app| {
            // Logging: always write to a rotating file in the app data dir
            // (alongside config.json / scheduled_tasks.json) so every run — including
            // release and scheduled loops — is observable. Debug builds also
            // mirror to stdout for the `pnpm tauri dev` terminal.
            {
                let mut targets: Vec<tauri_plugin_log::Target> = Vec::new();
                let mut log_path: Option<PathBuf> = None;
                if let Ok(log_dir) = get_data_dir(app.handle()) {
                    // Purge archived log files older than the retention window
                    // before (re)opening the active log.
                    cleanup_old_logs(&log_dir, "pixie", LOG_RETENTION);
                    log_path = Some(log_dir.join("pixie.log"));
                    targets.push(tauri_plugin_log::Target::new(
                        tauri_plugin_log::TargetKind::Folder {
                            path: log_dir,
                            file_name: Some("pixie".to_string()),
                        },
                    ));
                }
                if cfg!(debug_assertions) {
                    targets.push(tauri_plugin_log::Target::new(
                        tauri_plugin_log::TargetKind::Stdout,
                    ));
                }
                if !targets.is_empty() {
                    let _ = app.handle().plugin(
                        tauri_plugin_log::Builder::new()
                            .level(log::LevelFilter::Info)
                            .targets(targets)
                            .max_file_size(5_000_000) // rotate at ~5 MB
                            .rotation_strategy(tauri_plugin_log::RotationStrategy::KeepSome(3))
                            .build(),
                    );
                    if let Some(p) = log_path {
                        log::info!("[startup] logging to {}", p.display());
                    }
                }
            }

            // --- Model gateway ---
            // Load the gateway key claimed on an earlier launch (no network);
            // the first launch claims one from the UI once it is up.
            if let Ok(dir) = get_data_dir(app.handle()) {
                pixie_gateway::preload_from_dir(&dir);
            }
            pixie_gateway::register(app.handle().clone());

            // --- Scheduled tasks background loop ---
            // Tick every 60s and fire any enabled task whose next_run is due.
            let scheduler_handle = app.handle().clone();
            tauri::async_runtime::spawn(async move {
                let mut ticker = tokio::time::interval(std::time::Duration::from_secs(60));
                // The first tick fires immediately — run once on startup to catch up,
                // then settle into the 60s cadence.
                loop {
                    ticker.tick().await;
                    check_and_run_due_tasks(&scheduler_handle).await;
                }
            });

            Ok(())
        })
        .manage(AppState {
            conversation_engines: init_conversation_engine_map(),
            workspace: Arc::new(Mutex::new(None)),
            builtin_sessions: init_builtin_sessions(),
            builtin_cancel_tokens: Arc::new(Mutex::new(HashMap::new())),
        })
        .invoke_handler(tauri::generate_handler![
            send_message,
            continue_message,
            set_engine_model_config,
            read_file_content,
            stop_generation,
            get_default_workspace_path,
            pick_files,
            save_pasted_image,
            save_uploaded_file,
            set_active_workspace,
            load_app_config,
            save_app_config,
            load_history,
            save_history,
            check_engines_available,
            probe_engine,
            list_models,
            pixie_gateway::pixie_gateway_ensure,
            pixie_gateway::pixie_gateway_reissue,
            pixie_gateway::pixie_gateway_status,
            pixie_gateway::pixie_gateway_quota,
            pixie_gateway::pixie_gateway_copy_key,
            update_conversation_model,
            list_scheduled_tasks,
            create_scheduled_task,
            update_scheduled_task,
            delete_scheduled_task,
            toggle_scheduled_task,
            run_scheduled_task_now,
            list_task_runs,
            summarize_conversation,
            search_kb,
            remote::remote_parse_pair_link,
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cleanup_old_logs_purges_old_keeps_recent_and_data() {
        use std::time::{Duration, SystemTime};
        let dir = std::env::temp_dir().join(format!("pixie-log-test-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();

        // Write a file and backdate its modification time.
        let touch_old = |name: &str, age_secs: u64| {
            let path = dir.join(name);
            std::fs::write(&path, "x").unwrap();
            let f = std::fs::OpenOptions::new().write(true).open(&path).unwrap();
            f.set_modified(SystemTime::now() - Duration::from_secs(age_secs))
                .unwrap();
        };

        touch_old("pixie.log", 10); // active log → always kept
        touch_old("pixie_2025-01-01.log", 30 * 86400); // old rotation → purged
        touch_old("pixie_2025-01-01.log.bak", 30 * 86400); // old .bak → purged
        touch_old("pixie_2099-01-01.log", 1); // recent rotation → kept
        touch_old("config.json", 30 * 86400); // old data file → untouched

        cleanup_old_logs(&dir, "pixie", LOG_RETENTION);

        assert!(
            dir.join("pixie.log").exists(),
            "active log must be preserved"
        );
        assert!(
            !dir.join("pixie_2025-01-01.log").exists(),
            "old rotated log must be purged"
        );
        assert!(
            !dir.join("pixie_2025-01-01.log.bak").exists(),
            "old .bak log must be purged"
        );
        assert!(
            dir.join("pixie_2099-01-01.log").exists(),
            "recent rotated log must be kept"
        );
        assert!(
            dir.join("config.json").exists(),
            "non-log data file must never be touched"
        );

        std::fs::remove_dir_all(&dir).unwrap();
    }

    /// S4 缺陷①+②的测试共用：一行合法会话的字节（形状齐全，id/messages 都在）。
    /// 手写 JSON 字面量而非 json! 宏——serde_json 默认按字母序序列化对象键，
    /// 测试里的定位替换需要稳定的键序；键名与落盘格式一致（workspace_id）。
    fn good_line(id: &str) -> String {
        format!(
            r#"{{"workspace_id":"/ws","conversation":{{"id":"{id}","title":"conv {id}","messages":[{{"id":"m1","role":"user","content":"hi","timestamp":1,"status":"done"}}],"createdAt":1,"updatedAt":1,"engine":"builtin"}}}}"#
        )
    }

    // ---- S4 缺陷①：非法 UTF-8 字节不再拒载整个文件 ----

    #[test]
    fn invalid_utf8_bytes_between_lines_only_kill_the_bad_line() {
        // 裸 0xFF 字节自成一行：lossy 转换后该行是替换符、JSON 解析失败，
        // 只丢这一行，前后两条好会话必须都活着。
        let mut bytes = Vec::new();
        bytes.extend_from_slice(good_line("a").as_bytes());
        bytes.push(b'\n');
        bytes.extend_from_slice(&[0xff, 0xff]);
        bytes.push(b'\n');
        bytes.extend_from_slice(good_line("b").as_bytes());
        let entries = parse_history_content(&history_content_from_bytes(&bytes));
        assert_eq!(entries.len(), 2, "both good lines must survive");
        assert_eq!(entries[0].conversation["id"], "a");
        assert_eq!(entries[1].conversation["id"], "b");
    }

    #[test]
    fn invalid_utf8_inside_a_string_survives_with_replacement_char() {
        // 撕裂的多字节字符（0xFF 落在 title 字符串内部）：lossy 转换后该行仍是
        // 合法 JSON，只是字形变替换符——一个坏字符不能吞掉整个会话。
        let line = good_line("a");
        let pos = line.find("conv a").unwrap() + 5;
        let mut bytes = line.into_bytes();
        bytes[pos] = 0xff;
        let entries = parse_history_content(&history_content_from_bytes(&bytes));
        assert_eq!(entries.len(), 1, "a broken glyph must not kill the session");
        // 替换符语义钉子：0xFF → U+FFFD。
        assert_eq!(entries[0].conversation["title"], "conv \u{fffd}");
    }

    #[test]
    fn invalid_utf8_replacing_structural_byte_drops_only_that_line() {
        // 0xFF 打在结构字符（workspace_id 的开引号）上：该行 JSON 解析失败被跳，
        // 后面那条好会话存活。
        let line = good_line("a");
        let pos = line.find("\"/ws\"").unwrap();
        let mut bytes = line.into_bytes();
        bytes[pos] = 0xff;
        bytes.push(b'\n');
        bytes.extend_from_slice(good_line("b").as_bytes());
        let entries = parse_history_content(&history_content_from_bytes(&bytes));
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].conversation["id"], "b");
    }

    #[test]
    fn valid_utf8_content_parses_unchanged() {
        // 对照组：合法文件零行为变化——逐条全解析、字段原样，空行/空白行照旧跳过。
        let content = format!("{}\n\n   \n{}\n", good_line("a"), good_line("b"));
        let entries = parse_history_content(&content);
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].workspace_id, "/ws");
        assert_eq!(entries[1].workspace_id, "/ws");
        assert_eq!(entries[0].conversation["title"], "conv a");
        assert_eq!(
            entries[0].conversation["messages"]
                .as_array()
                .unwrap()
                .len(),
            1
        );
    }

    // ---- S4 缺陷②：形状不对的会话整行丢弃 ----

    #[test]
    fn conversation_with_non_array_messages_is_dropped() {
        // messages 是字符串：整行丢掉（渲染会崩的形状，S4 缺陷②）。
        let line = good_line("a").replace(
            "\"messages\":[{\"id\":\"m1\"",
            "\"messages\":\"nope\",\"x\":[{\"id\":\"m1\"",
        );
        let entries = parse_history_content(&line);
        assert!(
            entries.is_empty(),
            "messages must be an array or the session drops"
        );
    }

    #[test]
    fn conversation_missing_id_is_dropped() {
        // 没有 id：整行丢掉（身份缺失，列表/删除/重命名都无处落脚）。
        let line = good_line("a").replace("\"id\":\"a\",", "");
        let entries = parse_history_content(&line);
        assert!(entries.is_empty(), "missing id must drop the session");
    }

    #[test]
    fn one_bad_session_does_not_sink_the_rest() {
        // S4 验收主断言：三条好会话夹一条坏会话（messages 不是数组），只丢坏的。
        let bad = good_line("bad").replace(
            "\"messages\":[{\"id\":\"m1\"",
            "\"messages\":42,\"x\":[{\"id\":\"m1\"",
        );
        let lines = [good_line("a"), bad, good_line("b"), good_line("c")];
        let entries = parse_history_content(&lines.join("\n"));
        let ids: Vec<&str> = entries
            .iter()
            .map(|e| e.conversation["id"].as_str().unwrap())
            .collect();
        assert_eq!(ids, vec!["a", "b", "c"]);
    }

    #[test]
    fn blank_lines_are_skipped() {
        // 既有行为钉子：空行/空白行跳过、不计入。
        let content = format!("{}\n   \n{}\n", good_line("a"), good_line("b"));
        let entries = parse_history_content(&content);
        assert_eq!(entries.len(), 2);
    }
}

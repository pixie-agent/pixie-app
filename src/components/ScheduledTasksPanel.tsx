import { useMemo, useState } from "react";
import { useTranslation } from "react-i18next";
import type { ScheduledTask, ScheduleSpec, TaskRunRecord, WorkspaceState } from "../types";

interface ScheduledTasksPanelProps {
  workspaces: WorkspaceState[];
  tasks: ScheduledTask[];
  runs: TaskRunRecord[];
  onCreate: (input: {
    name: string;
    workspace: string;
    prompt: string;
    schedule: ScheduleSpec;
    enabled: boolean;
    engine: "builtin";
  }) => Promise<ScheduledTask | void>;
  onUpdate: (task: ScheduledTask) => Promise<void>;
  /** App wraps this in the in-app confirm dialog before deleting. */
  onDelete: (id: string) => void;
  onToggle: (id: string, enabled: boolean) => Promise<void>;
  onRunNow: (id: string) => Promise<void>;
  onClose: () => void;
}

function pad(n: number): string {
  return String(n).padStart(2, "0");
}

function formatSchedule(s: ScheduleSpec): string {
  switch (s.type) {
    case "daily_time":
      return `${pad(s.hour)}:${pad(s.minute)}`;
    case "weekdays_time":
      return `${pad(s.hour)}:${pad(s.minute)}`;
    case "every_n_minutes":
      return `${s.minutes}`;
    case "every_n_hours":
      return `${s.hours}`;
  }
}

/** Past-only relative time: 刚刚 / n 分钟前 / … */
function relAgo(iso: string | null, t: (k: string, o?: Record<string, unknown>) => string): string {
  if (!iso) return "—";
  const ts = Date.parse(iso);
  if (Number.isNaN(ts)) return "—";
  const mins = Math.floor((Date.now() - ts) / 60000);
  if (mins < 1) return t("tasks.justNow");
  if (mins < 60) return t("tasks.mAgo", { n: mins });
  const hours = Math.floor(mins / 60);
  if (hours < 24) return t("tasks.hAgo", { n: hours });
  return t("tasks.dAgo", { n: Math.floor(hours / 24) });
}

/** Upcoming run shown as a compact absolute stamp (locale follows the system). */
function relNext(iso: string | null): string {
  if (!iso) return "—";
  const ts = Date.parse(iso);
  if (Number.isNaN(ts)) return "—";
  const d = new Date(ts);
  const sameDay = new Date().toDateString() === d.toDateString();
  return sameDay
    ? `${pad(d.getHours())}:${pad(d.getMinutes())}`
    : `${d.getMonth() + 1}/${d.getDate()} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

interface Draft {
  id: string | null; // null => creating a new task
  name: string;
  workspace: string;
  prompt: string;
  scheduleType: ScheduleSpec["type"];
  hour: number;
  minute: number;
  minutes: number;
  hours: number;
  enabled: boolean;
}

function emptyDraft(defaultWorkspace: string): Draft {
  return {
    id: null,
    name: "",
    workspace: defaultWorkspace,
    prompt: "",
    scheduleType: "daily_time",
    hour: 9,
    minute: 0,
    minutes: 30,
    hours: 1,
    enabled: true,
  };
}

function taskToDraft(t: ScheduledTask): Draft {
  return {
    id: t.id,
    name: t.name,
    workspace: t.workspace,
    prompt: t.prompt,
    scheduleType: t.schedule.type,
    hour: t.schedule.type === "daily_time" || t.schedule.type === "weekdays_time" ? t.schedule.hour : 9,
    minute: t.schedule.type === "daily_time" || t.schedule.type === "weekdays_time" ? t.schedule.minute : 0,
    minutes: t.schedule.type === "every_n_minutes" ? t.schedule.minutes : 30,
    hours: t.schedule.type === "every_n_hours" ? t.schedule.hours : 1,
    enabled: t.enabled,
  };
}

function buildSpec(d: Draft): ScheduleSpec {
  switch (d.scheduleType) {
    case "daily_time":
      return { type: "daily_time", hour: d.hour, minute: d.minute };
    case "weekdays_time":
      return { type: "weekdays_time", hour: d.hour, minute: d.minute };
    case "every_n_minutes":
      return { type: "every_n_minutes", minutes: d.minutes };
    case "every_n_hours":
      return { type: "every_n_hours", hours: d.hours };
  }
}

export default function ScheduledTasksPanel({
  workspaces,
  tasks,
  runs,
  onCreate,
  onUpdate,
  onDelete,
  onToggle,
  onRunNow,
  onClose,
}: ScheduledTasksPanelProps) {
  const { t } = useTranslation();
  const [draft, setDraft] = useState<Draft | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [expandedRun, setExpandedRun] = useState<string | null>(null);

  const workspaceName = (path: string) =>
    workspaces.find((w) => w.path === path)?.name ??
    path.split("/").filter(Boolean).pop() ??
    path;

  // Latest-first run history, capped for display.
  const recentRuns = useMemo(
    () =>
      [...runs]
        .sort((a, b) => Date.parse(b.finished_at) - Date.parse(a.finished_at))
        .slice(0, 50),
    [runs]
  );

  const startNew = () => {
    setError(null);
    setDraft(emptyDraft(workspaces[0]?.path ?? ""));
  };

  const saveDraft = async () => {
    if (!draft) return;
    if (!draft.name.trim() || !draft.workspace || !draft.prompt.trim()) return;
    const spec = buildSpec(draft);
    try {
      if (draft.id) {
        // Preserve schedule-derived runtime fields; backend recomputes next_run.
        await onUpdate({
          id: draft.id,
          name: draft.name.trim(),
          workspace: draft.workspace,
          prompt: draft.prompt.trim(),
          schedule: spec,
          enabled: draft.enabled,
          engine: "builtin",
          next_run: null,
          last_run: null,
        });
      } else {
        await onCreate({
          name: draft.name.trim(),
          workspace: draft.workspace,
          prompt: draft.prompt.trim(),
          schedule: spec,
          enabled: draft.enabled,
          engine: "builtin",
        });
      }
      setDraft(null);
      setError(null);
    } catch (e) {
      setError(String(e));
    }
  };

  const draftValid =
    !!draft && !!draft.name.trim() && !!draft.workspace && !!draft.prompt.trim();

  const scheduleLabel = (s: ScheduleSpec) => {
    switch (s.type) {
      case "daily_time":
        return t("tasks.scheduleDailyTime") + ` ${formatSchedule(s)}`;
      case "weekdays_time":
        return t("tasks.scheduleWeekdaysTime") + ` ${formatSchedule(s)}`;
      case "every_n_minutes":
        return t("tasks.scheduleEveryMinutes") + ` ${s.minutes} ${t("tasks.minutes")}`;
      case "every_n_hours":
        return t("tasks.scheduleEveryHours") + ` ${s.hours} ${t("tasks.hours")}`;
    }
  };

  return (
    <div className="flex flex-col flex-1 min-h-0 bg-[var(--bg)]">
      <div className="page" style={{ paddingTop: 12 }}>
        <div className="page-head">
          <button className="page-back" onClick={onClose} aria-label={t("common.back")}>
            ←
          </button>
          <span>{t("tasks.title")}</span>
        </div>

        {/* Create / edit form */}
        {draft && (
          <section className="task-card" style={{ marginBottom: 16 }}>
            <div className="t-head">
              <span className="t-name">{draft.id ? t("tasks.editTask") : t("tasks.create")}</span>
            </div>

            <div style={{ marginTop: 12 }}>
              <div className="cfield">
                <label>{t("tasks.name")}</label>
                <input
                  value={draft.name}
                  onChange={(e) => setDraft({ ...draft, name: e.target.value })}
                  placeholder={t("tasks.namePlaceholder")}
                />
              </div>

              <div className="cfield">
                <label>{t("tasks.workspace")}</label>
                <select
                  value={draft.workspace}
                  onChange={(e) => setDraft({ ...draft, workspace: e.target.value })}
                >
                  {workspaces.length === 0 && <option value="">—</option>}
                  {workspaces.map((w) => (
                    <option key={w.path} value={w.path}>
                      {w.name}
                    </option>
                  ))}
                </select>
              </div>

              <div className="cfield">
                <label>{t("tasks.prompt")}</label>
                <textarea
                  value={draft.prompt}
                  onChange={(e) => setDraft({ ...draft, prompt: e.target.value })}
                  placeholder={t("tasks.promptPlaceholder")}
                />
              </div>

              <div className="cfield">
                <label>{t("tasks.schedule")}</label>
                <select
                  value={draft.scheduleType}
                  onChange={(e) =>
                    setDraft({ ...draft, scheduleType: e.target.value as ScheduleSpec["type"] })
                  }
                >
                  <option value="daily_time">{t("tasks.scheduleDailyTime")}</option>
                  <option value="weekdays_time">{t("tasks.scheduleWeekdaysTime")}</option>
                  <option value="every_n_minutes">{t("tasks.scheduleEveryMinutes")}</option>
                  <option value="every_n_hours">{t("tasks.scheduleEveryHours")}</option>
                </select>
              </div>

              {(draft.scheduleType === "daily_time" ||
                draft.scheduleType === "weekdays_time") && (
                <div className="cfield">
                  <label>
                    {t("tasks.hour")}/{t("tasks.minute")}
                  </label>
                  <input
                    type="time"
                    value={`${pad(draft.hour)}:${pad(draft.minute)}`}
                    onChange={(e) => {
                      const [h, m] = e.target.value.split(":").map((n) => parseInt(n, 10));
                      setDraft({
                        ...draft,
                        hour: Number.isNaN(h) ? draft.hour : h,
                        minute: Number.isNaN(m) ? draft.minute : m,
                      });
                    }}
                  />
                </div>
              )}

              {draft.scheduleType === "every_n_minutes" && (
                <div className="cfield">
                  <label>{t("tasks.minutes")}</label>
                  <input
                    type="number"
                    min={1}
                    value={draft.minutes}
                    onChange={(e) =>
                      setDraft({ ...draft, minutes: Math.max(1, Number(e.target.value) || 1) })
                    }
                  />
                </div>
              )}

              {draft.scheduleType === "every_n_hours" && (
                <div className="cfield">
                  <label>{t("tasks.hours")}</label>
                  <input
                    type="number"
                    min={1}
                    value={draft.hours}
                    onChange={(e) =>
                      setDraft({ ...draft, hours: Math.max(1, Number(e.target.value) || 1) })
                    }
                  />
                </div>
              )}

              <div className="srow" style={{ paddingLeft: 0, paddingRight: 0 }}>
                <span>{draft.enabled ? t("tasks.enabled") : t("tasks.disabled")}</span>
                <button
                  className={`toggle ${draft.enabled ? "on" : ""}`}
                  onClick={() => setDraft({ ...draft, enabled: !draft.enabled })}
                  aria-pressed={draft.enabled}
                />
              </div>

              {error && <p className="banner-danger" style={{ padding: "8px 12px" }}>{error}</p>}

              <div style={{ display: "flex", gap: 8, marginTop: 12 }}>
                <button
                  className="btn btn-primary"
                  style={{ flex: 1 }}
                  onClick={saveDraft}
                  disabled={!draftValid}
                >
                  {draft.id ? t("common.save") : t("common.confirm")}
                </button>
                <button
                  className="btn"
                  style={{ background: "var(--surface-2)" }}
                  onClick={() => {
                    setDraft(null);
                    setError(null);
                  }}
                >
                  {t("common.cancel")}
                </button>
              </div>
            </div>
          </section>
        )}

        {!draft && (
          <button className="btn btn-primary" style={{ width: "100%" }} onClick={startNew} disabled={workspaces.length === 0}>
            ＋ {t("tasks.create")}
          </button>
        )}

        {/* Task list */}
        <div style={{ marginTop: 14 }}>
          {tasks.length === 0 && !draft && (
            <div style={{ textAlign: "center", padding: "28px 0", color: "var(--text-3)" }}>
              <div style={{ fontSize: 15, color: "var(--text-2)" }}>{t("tasks.noTasks")}</div>
              <div style={{ fontSize: 12, marginTop: 6 }}>{t("tasks.noTasksSub")}</div>
            </div>
          )}
          {tasks.map((task) => {
            const wsMissing = !workspaces.some((w) => w.path === task.workspace);
            return (
              <div key={task.id} className="task-card">
                <div className="t-head">
                  <span className="t-name">{task.name}</span>
                  <span className={`task-tag ${task.enabled ? "ok" : "paused"}`}>
                    {task.enabled ? t("tasks.enabled") : t("tasks.disabled")}
                  </span>
                  <button
                    className={`toggle ${task.enabled ? "on" : ""}`}
                    onClick={() => onToggle(task.id, !task.enabled)}
                    title={task.enabled ? t("tasks.enabled") : t("tasks.disabled")}
                    aria-pressed={task.enabled}
                  />
                </div>

                <div className="t-sub">
                  <span style={wsMissing ? { color: "var(--danger)" } : undefined}>
                    {wsMissing ? "⚠ " : "📁 "}
                    {workspaceName(task.workspace)}
                  </span>
                  <span>⏱ {scheduleLabel(task.schedule)}</span>
                  <span>
                    {t("tasks.nextRun")}: {relNext(task.next_run)}
                  </span>
                  <span>
                    {t("tasks.lastRun")}: {relAgo(task.last_run, t)}
                  </span>
                </div>

                <div className="t-actions">
                  <button className="btn btn-sm" onClick={() => onRunNow(task.id)}>
                    {t("tasks.runNow")}
                  </button>
                  <button
                    className="btn btn-sm"
                    onClick={() => {
                      setError(null);
                      setDraft(taskToDraft(task));
                    }}
                  >
                    {t("common.edit")}
                  </button>
                  <button
                    className="btn btn-sm"
                    style={{ color: "var(--danger)" }}
                    onClick={() => onDelete(task.id)}
                  >
                    {t("common.delete")}
                  </button>
                </div>
              </div>
            );
          })}
        </div>

        {/* Recent runs */}
        {recentRuns.length > 0 && (
          <section style={{ marginTop: 18 }}>
            <div className="seclabel">{t("tasks.runsTitle")}</div>
            <div>
              {recentRuns.map((r) => (
                <div key={r.id} className="task-card">
                  <button
                    onClick={() => setExpandedRun(expandedRun === r.id ? null : r.id)}
                    className="t-head"
                    style={{ width: "100%", background: "none", border: "none", padding: 0, cursor: "pointer" }}
                  >
                    <span className="t-name">{r.task_name}</span>
                    <span className={`task-tag ${r.status === "ok" ? "ok" : "error"}`}>
                      {r.status === "ok" ? t("tasks.runOk") : t("tasks.runError")}
                    </span>
                    <span style={{ fontSize: 12, color: "var(--text-3)", flexShrink: 0 }}>
                      {relAgo(r.finished_at, t)}
                    </span>
                  </button>
                  <div className="t-sub">
                    <span>📁 {workspaceName(r.workspace)}</span>
                  </div>
                  {expandedRun === r.id && (
                    <div style={{ marginTop: 10, fontSize: 13 }}>
                      <div style={{ color: "var(--text-3)", fontSize: 12, marginBottom: 4 }}>
                        {t("tasks.prompt")}
                      </div>
                      <div
                        className="proc-details"
                        style={{ display: "block", position: "static", maxHeight: 140, overflowY: "auto", whiteSpace: "pre-wrap" }}
                      >
                        {r.prompt}
                      </div>
                      <div style={{ color: "var(--text-3)", fontSize: 12, margin: "8px 0 4px" }}>
                        {t("tasks.runResult")}
                      </div>
                      <div
                        className="proc-details"
                        style={{ display: "block", position: "static", maxHeight: 220, overflowY: "auto", whiteSpace: "pre-wrap" }}
                      >
                        {r.result || (r.status === "error" ? "—" : "—")}
                      </div>
                    </div>
                  )}
                </div>
              ))}
            </div>
          </section>
        )}
      </div>
    </div>
  );
}

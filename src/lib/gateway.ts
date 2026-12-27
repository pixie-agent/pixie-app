/**
 * Zero-config model, frontend side (API contract: model-gateway `docs/keys-api.md`
 * and `docs/portal.md`). Claiming, storing and swapping the key is done by the
 * Rust backend (`src-tauri/src/pixie_gateway.rs`); this module only relays.
 *
 * - On first launch `ensureGatewayModel()` has the backend claim a key for this
 *   device and keep it in the app data directory. Every later launch reuses it.
 *   Nothing to configure — users who want their own model fill in "Custom model"
 *   in Settings, and that takes precedence.
 * - Concurrent callers share one request (keys are never claimed twice). After a
 *   failed claim, automatic calls wait 30 s; a user click passes `force` and
 *   asks right away.
 * - The key itself never passes through here: the status only carries a mask.
 *   Only an explicit "copy key" click calls `readGatewayKeyForCopy`, which hands
 *   the plaintext to the clipboard so it can be pasted into the gateway portal
 *   to log in, check usage or top up.
 * - Also hosts the small pure helpers the Settings card needs: how to write a
 *   token count, how many days are left, whether a custom model is filled in.
 */

import { invoke, isTauri } from "@tauri-apps/api/core";
import { listen, type UnlistenFn } from "@tauri-apps/api/event";

export type GatewaySource = "custom" | "gateway" | "none";

/** Why a key request failed (stable values; the wording is the UI's job). */
export type GatewayErrorCode = "unreachable" | "timeout" | "server_error" | "refused" | "bad_reply";

/** Reply of `pixie_gateway_status` / `_ensure` / `_reissue` (never the plaintext key). */
export interface GatewayStatus {
  /** Where the model in use comes from. */
  activeSource: GatewaySource;
  /** Whether this device holds a key. */
  hasKey: boolean;
  /** The gateway that issued the key and the model it is used with (`null` without a key). */
  url: string | null;
  model: string | null;
  keyMask: string | null;
  expiresAt: string | null;
  quotaTokens: number | null;
  /** The gateway's self-serve portal — also where the key logs you in. */
  portalUrl: string;
  /** Why the last key request failed (the gateway's own wording, or "cannot reach"); `null` after a success. */
  error: string | null;
  errorCode?: GatewayErrorCode | null;
}

/** What the gateway reports about a key (`GET /v1/me`). */
export interface GatewayQuota {
  keyMask: string | null;
  /** `null` = unlimited. */
  quotaTokens: number | null;
  used: number;
  remaining: number | null;
  expiresAt: string | null;
  disabled: boolean;
  expired: boolean;
  salesEnabled: boolean;
}

export interface GatewayQuotaReply {
  ok: boolean;
  quota: GatewayQuota | null;
  error: string | null;
  errorCode?: GatewayErrorCode | null;
}

/** The three settings fields that make up a custom model. Filling in any one of
 *  them means the whole set is the user's and the gateway key steps aside — the
 *  same rule the backend applies. */
export const CUSTOM_MODEL_KEYS = ["ANTHROPIC_API_KEY", "ANTHROPIC_BASE_URL", "ANTHROPIC_MODEL"] as const;

/** The gateway portal, used until the backend reports the address of the key in use. */
export const GATEWAY_PORTAL_URL = "https://gateway.1forgen.site/portal";

/** Backend event fired whenever the stored key or the last failure changes, e.g.
 *  after a key was swapped in silently during a turn. Payload: `GatewayStatus`. */
export const GATEWAY_CHANGED_EVENT = "pixie-gateway-changed";

/** Automatic retries after a failed claim wait at least this long (user clicks do not). */
export const GATEWAY_RETRY_MS = 30_000;

let latestStatus: GatewayStatus | null = null;
let inflightEnsure: Promise<GatewayStatus | null> | null = null;
let lastAttemptAt = 0;
const listeners = new Set<() => void>();
let eventSubscription: Promise<UnlistenFn> | null = null;

function canInvoke(): boolean {
  try {
    return isTauri();
  } catch {
    return false;
  }
}

function setStatus(next: GatewayStatus | null): void {
  latestStatus = next;
  for (const listener of listeners) listener();
}

/** The gateway state as last reported (`null` until asked). */
export function gatewayStatus(): GatewayStatus | null {
  return latestStatus;
}

/** Whether a key request is in flight right now. */
export function gatewayClaiming(): boolean {
  return inflightEnsure !== null;
}

export function subscribeGateway(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/**
 * Make sure this device holds a gateway key. With a key held, its status is
 * returned without any network access; without one, a key is claimed.
 * Concurrent callers share the same request. For 30 s after a failed claim,
 * automatic calls do not ask again and just return the last status; `force`
 * (a user click, or the network just came back) asks right away.
 * Outside the app (browser preview): `null`.
 */
export function ensureGatewayModel(options: { force?: boolean } = {}): Promise<GatewayStatus | null> {
  if (!canInvoke()) return Promise.resolve(null);
  if (inflightEnsure) return inflightEnsure;
  if (
    !options.force &&
    latestStatus &&
    !latestStatus.hasKey &&
    Date.now() - lastAttemptAt < GATEWAY_RETRY_MS
  ) {
    return Promise.resolve(latestStatus);
  }
  lastAttemptAt = Date.now();
  // `reported` tells the `finally` block whether the subscribers already heard
  // about the outcome, so a failed request (no status to hand out) still tells
  // them that nothing is in flight any more.
  let reported = false;
  const run = invoke<GatewayStatus>("pixie_gateway_ensure", { force: Boolean(options.force) })
    .then((status) => {
      reported = true;
      setStatus(status);
      return status;
    })
    .catch(() => null)
    .finally(() => {
      if (inflightEnsure === run) inflightEnsure = null;
      if (!reported) listeners.forEach((listener) => listener());
    });
  inflightEnsure = run;
  return run;
}

/**
 * Forward the changes the backend reports on its own to the subscribers.
 * Calling it again returns the same subscription; the returned function stops it.
 */
export function listenGatewayEvents(): Promise<UnlistenFn> {
  if (!eventSubscription) {
    eventSubscription = (async () => {
      if (!canInvoke()) return () => {};
      const unlisten = await listen<GatewayStatus>(GATEWAY_CHANGED_EVENT, (event) => {
        setStatus(event.payload);
      });
      return () => {
        unlisten();
        eventSubscription = null;
      };
    })().catch(() => () => {});
  }
  return eventSubscription;
}

/** The user asked for a new key (the old one expired, was disabled or ran out
 *  of quota): claim another one. If that fails, the old key stays in place. */
export async function reissueGatewayModel(): Promise<GatewayStatus | null> {
  if (!canInvoke()) return null;
  try {
    const status = await invoke<GatewayStatus>("pixie_gateway_reissue");
    setStatus(status);
    return status;
  } catch {
    return null;
  }
}

/** Read this device's gateway state (no network, claims nothing). */
export async function fetchGatewayStatus(): Promise<GatewayStatus | null> {
  if (!canInvoke()) return null;
  try {
    const status = await invoke<GatewayStatus>("pixie_gateway_status");
    setStatus(status);
    return status;
  } catch {
    return null;
  }
}

/** Ask the gateway how much quota the key has left (`GET /v1/me`). On failure: `ok: false` and the reason. */
export async function fetchGatewayQuota(): Promise<GatewayQuotaReply | null> {
  if (!canInvoke()) return null;
  try {
    return await invoke<GatewayQuotaReply>("pixie_gateway_quota");
  } catch {
    return { ok: false, quota: null, error: "quota request failed" };
  }
}

/** Only for an explicit "copy key" click: returns the plaintext key so it can be
 *  pasted into the portal. Do not call it from anywhere else, and do not keep
 *  the result around. */
export async function readGatewayKeyForCopy(): Promise<string | null> {
  if (!canInvoke()) return null;
  try {
    const key = await invoke<string>("pixie_gateway_copy_key");
    return typeof key === "string" && key.trim() ? key.trim() : null;
  } catch {
    return null;
  }
}

/** Whether the user filled in a custom model (any of the three fields). Whitespace does not count. */
export function hasCustomModelConfig(
  cfg: Record<string, string | undefined> | null | undefined,
): boolean {
  if (!cfg) return false;
  return CUSTOM_MODEL_KEYS.some((key) => Boolean(cfg[key]?.trim()));
}

/** 200000 → "200k", 15320 → "15.3k", 1250000 → "1.25M"; not a number → "—". */
export function formatTokens(tokens: number | null | undefined): string {
  if (typeof tokens !== "number" || !Number.isFinite(tokens) || tokens < 0) return "—";
  if (tokens < 1_000) return String(Math.round(tokens));
  if (tokens < 1_000_000) {
    const k = tokens / 1_000;
    const text = k >= 100 ? Math.round(k).toString() : k.toFixed(1).replace(/\.0$/, "");
    return `${text}k`;
  }
  const m = tokens / 1_000_000;
  const text = m >= 100 ? Math.round(m).toString() : m.toFixed(2).replace(/\.?0+$/, "");
  return `${text}M`;
}

/** Days until `expiresAt` (rounded up; 0 once passed). No or unreadable date: `null`. */
export function daysRemaining(expiresAt: string | null | undefined, nowMs = Date.now()): number | null {
  if (!expiresAt) return null;
  const target = Date.parse(expiresAt);
  if (!Number.isFinite(target)) return null;
  const diff = target - nowMs;
  if (diff <= 0) return 0;
  return Math.ceil(diff / 86_400_000);
}

/** An ISO date as YYYY-MM-DD in the device's time zone; unreadable → "". */
export function formatIsoDate(iso: string | null | undefined): string {
  if (!iso) return "";
  const ms = Date.parse(iso);
  if (!Number.isFinite(ms)) return "";
  const date = new Date(ms);
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${date.getFullYear()}-${month}-${day}`;
}

/** How much of the quota is used, in percent (0–100). Unlimited or not a number: `null`. */
export function quotaPercentUsed(quota: { quotaTokens: number | null; used: number }): number | null {
  if (quota.quotaTokens === null || !Number.isFinite(quota.quotaTokens) || quota.quotaTokens <= 0) {
    return null;
  }
  const used = Number.isFinite(quota.used) && quota.used > 0 ? quota.used : 0;
  return Math.min(100, Math.max(0, Math.round((used / quota.quotaTokens) * 100)));
}

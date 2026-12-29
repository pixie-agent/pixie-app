/**
 * Wording for a failed turn.
 *
 * The backend reports a failed model request as a stable `kind` plus the
 * endpoint's own message (`ResponseError`); its "nothing configured" error ends
 * with a stable marker. This module turns that into one line in the user's
 * language and into what they can do about it, so the banner does not have to
 * show English prose from the backend or match on it.
 */

import i18n from "../i18n";
import { gatewayStatus } from "./gateway";
import type { ResponseError } from "../types";

/** Stable marker at the end of the backend's "no model configured" error. */
export const NOT_CONFIGURED_MARKER = "builtin_model_not_configured";

/** What the banner offers besides dismissing it. */
export type ModelFailureAction = "claim-key";

export interface ModelFailure {
  /** One line for the banner. */
  text: string;
  action: ModelFailureAction | null;
}

type FailureInput = Pick<ResponseError, "error"> &
  Partial<Pick<ResponseError, "kind" | "status" | "detail" | "renew_error">>;

function line(key: string, options?: Record<string, unknown>): string {
  return i18n.t(`modelError.${key}`, options);
}

/** The gateway says "out of quota" only in so many words; anything else is
 *  ordinary rate limiting (same rule as the backend's). */
function mentionsQuota(text: string): boolean {
  return text.includes("额度") || text.toLowerCase().includes("quota");
}

/** No model is available: either the custom model has no key, or no gateway
 *  key has been claimed (yet). The gateway's reason for the last failed claim
 *  is included when there is one. */
export function modelNotConfigured(): ModelFailure {
  if (gatewayStatus()?.activeSource === "custom") {
    // The AI service card is removed (story E): the remedy is a config.json
    // preseed, not a settings page — so no action button here.
    return { text: line("customMissingKey"), action: null };
  }
  const reason = gatewayStatus()?.error;
  return {
    text: reason ? `${line("notConfigured")} ${line("withReason", { reason })}` : line("notConfigured"),
    action: "claim-key",
  };
}

/** Word a failure for the banner. Errors that are not a failed model request
 *  (no `kind`) are shown as the backend wrote them. */
export function describeModelFailure(failure: FailureInput): ModelFailure {
  const raw = failure.error ?? "";
  if (raw.includes(NOT_CONFIGURED_MARKER)) return modelNotConfigured();
  if (!failure.kind) return { text: raw, action: null };

  const detail = failure.detail?.trim() || null;
  const status = typeof failure.status === "number" ? failure.status : null;
  // What the endpoint answered, in parentheses: status, message, or both.
  const suffix = (text: string): string => {
    if (status !== null && detail) return `${text}${line("suffixBoth", { status, detail })}`;
    if (status !== null) return `${text}${line("suffixStatus", { status })}`;
    return detail ? `${text}${line("suffixDetail", { detail })}` : text;
  };

  switch (failure.kind) {
    case "http": {
      // A gateway key that was rejected and could not be swapped: the old key
      // is still in place. The banner only tells (story E removed the settings
      // entry, so these gateway banners carry no action button).
      if (status === 401 && failure.renew_error) {
        return { text: suffix(line("keyStale", { reason: failure.renew_error })), action: null };
      }
      if (status === 401 || status === 403) {
        return { text: suffix(line("keyRejected")), action: null };
      }
      if (status === 429) {
        if (detail && mentionsQuota(detail)) {
          return { text: suffix(line("quotaExhausted")), action: null };
        }
        return { text: suffix(line("rateLimited")), action: null };
      }
      if (status !== null && status >= 500) {
        return { text: suffix(line("serverError")), action: null };
      }
      return { text: suffix(line("httpError")), action: null };
    }
    case "network":
      // The endpoint's own wording for these is internal ("Request failed: …").
      return { text: line("network"), action: null };
    case "timeout":
      return { text: line("timeout"), action: null };
    case "interrupted":
      return { text: line("interrupted"), action: null };
    default:
      return { text: detail ?? raw, action: null };
  }
}

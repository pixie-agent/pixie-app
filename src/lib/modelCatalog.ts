/**
 * The model picker's data rules (story E). The picker shows only when the
 * deduped catalog holds a real choice — 2 or more models. With 0 or 1 (the
 * gateway's single alias, no configuration, a failed or unsupported listing)
 * every model entry stays out of the DOM: no chip, no dropdown, no custom
 * input — not even a disabled remnant. The deduped list is the single source
 * both the chip and the dropdown render.
 */

import type { ModelEntry } from "../types";

/** Below this count the picker would be a fake choice and stays hidden. */
export const MODEL_PICKER_MIN = 2;

/** Drop blank ids and duplicates; the first occurrence wins, order kept. */
export function dedupeModels(models: ModelEntry[]): ModelEntry[] {
  const seen = new Set<string>();
  const deduped: ModelEntry[] = [];
  for (const m of models) {
    const id = (m.id ?? "").trim();
    if (!id || seen.has(id)) continue;
    seen.add(id);
    deduped.push({ ...m, id });
  }
  return deduped;
}

/** Show the picker only for a real choice: 2+ distinct models. */
export function showModelPicker(models: ModelEntry[]): boolean {
  return models.length >= MODEL_PICKER_MIN;
}

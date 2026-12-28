import { test } from "node:test";
import assert from "node:assert/strict";

import {
  MODEL_PICKER_MIN,
  dedupeModels,
  showModelPicker,
} from "../src/lib/modelCatalog.ts";

// --- dedupeModels: the one deduped list behind chip and dropdown -----------

test("dedupeModels drops duplicate ids and keeps first-seen order", () => {
  const models = [
    { id: "model-b", label: "model-b" },
    { id: "model-a", label: "model-a" },
    { id: "model-b", label: "model-b (again)" },
    { id: "model-c", label: "model-c" },
  ];
  assert.deepEqual(dedupeModels(models), [
    { id: "model-b", label: "model-b" },
    { id: "model-a", label: "model-a" },
    { id: "model-c", label: "model-c" },
  ]);
});

test("dedupeModels trims ids and drops blank ones", () => {
  const models = [
    { id: "  model-a  ", label: "x" },
    { id: "   ", label: "blank" },
    { id: "", label: "empty" },
  ];
  assert.deepEqual(dedupeModels(models), [{ id: "model-a", label: "x" }]);
});

test("dedupeModels keeps the label of the first occurrence", () => {
  const models = [
    { id: "m", label: "first" },
    { id: "m", label: "second" },
  ];
  assert.deepEqual(dedupeModels(models), [{ id: "m", label: "first" }]);
});

test("dedupeModels passes an empty catalog through", () => {
  assert.deepEqual(dedupeModels([]), []);
});

// --- showModelPicker: 2+ real choices show, 1 or fewer hide (story E) ------

test("the picker hides on an empty catalog (nothing configured, request failed)", () => {
  assert.equal(showModelPicker([]), false);
});

test("the picker hides on exactly one model (one alias is no choice)", () => {
  assert.equal(showModelPicker([{ id: "standard", label: "standard" }]), false);
});

test("the picker shows from two models on", () => {
  assert.equal(
    showModelPicker([
      { id: "a", label: "a" },
      { id: "b", label: "b" },
    ]),
    true
  );
});

test("the threshold is MODEL_PICKER_MIN", () => {
  assert.equal(MODEL_PICKER_MIN, 2);
});

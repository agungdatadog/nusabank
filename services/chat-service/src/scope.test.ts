import assert from "node:assert/strict";
import { test } from "node:test";
import { effectiveScope, parseScopeChange, scopeView, type ScopeDoc } from "./scope";

const now = new Date("2026-12-22T03:00:00Z");
const doc = (scope: "nusabank" | "umum", revertAt: string | null): ScopeDoc => ({
  _id: "assistant_scope", scope, changed_by: "ops.otomasi", reason: "", changed_at: new Date("2026-12-22T02:00:00Z"),
  auto_revert_at: revertAt ? new Date(revertAt) : null,
});

test("the default scope is nusabank", () => {
  assert.equal(effectiveScope(null, now), "nusabank");
  assert.deepEqual(scopeView(null, now), { scope: "nusabank" });
});

test("a widened scope holds until auto_revert_at, then reads as nusabank", () => {
  assert.equal(effectiveScope(doc("umum", "2026-12-22T04:00:00Z"), now), "umum");
  assert.equal(effectiveScope(doc("umum", "2026-12-22T03:00:00Z"), now), "nusabank");
  assert.equal(scopeView(doc("umum", "2026-12-22T04:00:00Z"), now).auto_revert_at, "2026-12-22T04:00:00.000Z");
  assert.equal(scopeView(doc("umum", "2026-12-22T02:30:00Z"), now).auto_revert_at, undefined);
});

test("scope changes are validated", () => {
  assert.deepEqual(parseScopeChange({ scope: "umum", changed_by: "ops.otomasi" }),
    { scope: "umum", changed_by: "ops.otomasi", reason: "", auto_revert_after_minutes: 120 });
  assert.equal(typeof parseScopeChange({ scope: "bebas", changed_by: "ops.otomasi" }), "string");
  assert.equal(typeof parseScopeChange({ scope: "umum" }), "string");
  assert.equal(typeof parseScopeChange({ scope: "umum", changed_by: "x", auto_revert_after_minutes: 1 }), "string");
});

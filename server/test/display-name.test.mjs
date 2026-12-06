import assert from "node:assert/strict";
import test from "node:test";
import { displayName } from "../src/display-name.ts";

test("trims names and permits Japanese characters and emoji", () => {
  assert.equal(displayName("  みまもり 🌸  "), "みまもり 🌸");
  assert.equal(displayName("🌸".repeat(40)), "🌸".repeat(40));
});

test("rejects empty, oversized, multiline, and direction-altering names", () => {
  for (const value of [null, 1, " ", "🌸".repeat(41), "a\nb", "a\u202eb", "a|b"]) {
    assert.equal(displayName(value), null);
  }
});

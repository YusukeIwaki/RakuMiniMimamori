import assert from "node:assert/strict";
import test from "node:test";
import { isRecentLocation, LOCATION_RETENTION_MS } from "../src/location-retention.ts";

test("location age is bounded by 24 hours and limited future clock skew", () => {
  const now = 2_000_000_000_000;
  const cutoff = now - LOCATION_RETENTION_MS;
  assert.equal(isRecentLocation(cutoff - 1, now), false);
  assert.equal(isRecentLocation(cutoff, now), false);
  assert.equal(isRecentLocation(cutoff + 1, now), true);
  assert.equal(isRecentLocation(now, now), true);
  assert.equal(isRecentLocation(now + 60_001, now), false);
  assert.equal(isRecentLocation(NaN, now), false);
});

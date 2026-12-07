import assert from "node:assert/strict";
import test from "node:test";
import { byteRange, readRelease } from "../src/ota-release.ts";

const valid = {
  packageName: "io.github.yusukeiwaki.rakuminimimamori",
  versionCode: 2, versionName: "0.2", bytes: 10, sha256: "a".repeat(64),
};

test("validates publication metadata for its specific app", () => {
  assert.deepEqual(readRelease("child", valid), valid);
  assert.equal(readRelease("parent", valid), null);
  for (const value of [
    { versionCode: 2.1 }, { versionCode: 0 }, { bytes: "10" }, { bytes: 0 },
    { versionName: "a\nb" }, { sha256: "A".repeat(64) }, { sha256: "../latest.apk" },
  ]) assert.equal(readRelease("child", { ...valid, ...value }), null);
});

test("bounds resumed requests to the APK size and rejects ambiguous offsets", () => {
  assert.deepEqual(byteRange("bytes=6-25", 10), { offset: 6, length: 4 });
  assert.deepEqual(byteRange("bytes=7-", 10), { offset: 7, length: 3 });
  assert.deepEqual(byteRange("bytes=0-0", 10), { offset: 0, length: 1 });
  for (const range of ["bytes=10-", "bytes=3-2", "bytes=-3", "bytes=0-1,3-5", "bytes=9007199254740999-"]) {
    assert.equal(byteRange(range, 10), null);
  }
});

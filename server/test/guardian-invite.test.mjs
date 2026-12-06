import test from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync, sign } from "node:crypto";
import { canUseInvite, rosterMatches, verifyGuardianRoster } from "../src/guardian-invite.ts";

test("only the expected invite phase before its expiry may advance", () => {
  assert.equal(canUseInvite("requested", "requested", 100, 99), true);
  assert.equal(canUseInvite("claimed", "claimed", 100, 100), false);
  assert.equal(canUseInvite("approved", "issued", 100, 99), false);
  assert.equal(canUseInvite("issued", "claimed", 100, 99), false);
});

const device = { id: "child", kind: "device", name: "Child", signPub: "key1", encPub: "key2" };
const parent = { id: "parent", kind: "parent", name: "Parent", signPub: "key3", encPub: "key4" };
const row = (m) => `member=${m.id}|${m.kind}|${m.name}|${m.signPub}|${m.encPub}|0`;
const list = (...members) => ["mimamori-keylist-v1", "version=2", ...members.map(row)].join("\n");

test("roster changes cannot introduce unknown guardians, replace keys, or omit required identities", () => {
  assert.equal(rosterMatches(list(device, parent), 2, [device, parent], ["child", "parent"]), true);
  assert.equal(rosterMatches(list(device, parent), 2, [device], ["child"]), false);
  assert.equal(rosterMatches(list(device, { ...parent, encPub: "changed" }), 2, [device, parent], ["child"]), false);
  assert.equal(rosterMatches(list(device), 2, [device, parent], ["child", "parent"]), false);
  assert.equal(rosterMatches(list(device, device), 2, [device], ["child"]), false);
  assert.equal(rosterMatches(list(device), 3, [device], ["child"]), false);
});

test("the child signature binds the approved roster", async () => {
  const { privateKey, publicKey } = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const jwk = publicKey.export({ format: "jwk" });
  const publicPoint = Buffer.concat([Buffer.from([4]), Buffer.from(jwk.x, "base64url"), Buffer.from(jwk.y, "base64url")]);
  const body = list(device, parent);
  const signature = sign("sha256", Buffer.from(body), privateKey).toString("base64");
  assert.equal(await verifyGuardianRoster(body, signature, publicPoint.toString("base64")), true);
  assert.equal(await verifyGuardianRoster(list(device), signature, publicPoint.toString("base64")), false);
  assert.equal(await verifyGuardianRoster(body, "AA==", publicPoint.toString("base64")), false);
});

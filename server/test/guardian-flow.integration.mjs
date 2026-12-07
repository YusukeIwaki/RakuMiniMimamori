import assert from "node:assert/strict";
import { createHash, generateKeyPairSync, randomBytes, randomUUID, sign } from "node:crypto";

const base = process.env.MIMAMORI_TEST_URL || "http://127.0.0.1:8787";
const suffix = randomUUID();
const makeKeys = () => {
  const keys = generateKeyPairSync("ec", { namedCurve: "prime256v1" });
  const publicJwk = keys.publicKey.export({ format: "jwk" });
  const point = Buffer.concat([Buffer.from([4]), Buffer.from(publicJwk.x, "base64url"), Buffer.from(publicJwk.y, "base64url")]);
  return { signPub: point.toString("base64"), encPub: point.toString("base64"), privateKey: keys.privateKey };
};
async function api(method, path, body, token, expected = 200) {
  const response = await fetch(base + path, {
    method,
    headers: { "Content-Type": "application/json", ...(token && { Authorization: "Bearer " + token }) },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const json = await response.json();
  assert.equal(response.status, expected, `${method} ${path}: ${json.error ?? json.reason ?? response.status}`);
  return json;
}
const loginKeys = new Map();
async function login(name) {
  if (!loginKeys.has(name)) loginKeys.set(name, makeKeys());
  const { signPub, encPub, privateKey } = loginKeys.get(name);
  return { ...await api("POST", "/auth/dev", { name: `${name}-${suffix}`, signPub, encPub }), privateKey };
}
async function pair(owner, label) {
  const deviceKeys = makeKeys();
  const deviceId = randomUUID();
  const request = { deviceId, deviceName: label, signPub: deviceKeys.signPub, encPub: deviceKeys.encPub };
  const { code } = await api("POST", "/pairing", request);
  await api("POST", "/pairing/confirm", { code, parentPubsJson: "{}" }, owner.token);
  const { deviceToken } = await api("GET", `/pairing/status?code=${code}&deviceId=${deviceId}`);
  await api("POST", "/pairing", request, undefined, 409);
  return { deviceId, deviceToken, ...deviceKeys };
}

assert.equal((await api("GET", "/health")).devAuth, true, "This suite needs an isolated local Worker");
const owner = await login("owner");
const guest = await login("candidate");
const stranger = await login("stranger");
const { familyId } = await api("POST", "/families", {}, owner.token);
const first = await pair(owner, "First");
const second = await pair(owner, "Second");
const ownerRoster = await api("GET", "/family", undefined, owner.token);
assert.equal(ownerRoster.deviceIds.length, 2);
await api("POST", "/families/invite", {}, owner.token, 410);
await api("POST", "/families/join", {}, guest.token, 410);

for (const [device, value] of [[first, "first-only"], [second, "second-only"]]) {
  const result = await api("PUT", "/config", {
    deviceId: device.deviceId, version: 1, expectedVersion: 0, sealedConfig: value, mirrors: { [owner.parentId]: value + "-mirror" },
  }, owner.token);
  assert.equal(result.ok, true);
}
assert.equal((await api("GET", "/config", undefined, second.deviceToken)).config.sealedConfig, "second-only");
assert.equal((await api("GET", "/config?deviceId=" + first.deviceId, undefined, owner.token)).config.sealedForParent, "first-only-mirror");
const stale = await api("PUT", "/config", { deviceId: first.deviceId, version: 2, expectedVersion: 0, sealedConfig: "stale" }, owner.token);
assert.equal(stale.ok, false);

await api("POST", "/guardian-invites/request", { deviceId: first.deviceId }, owner.token);
const { invite } = await api("GET", "/guardian-invites/pending", undefined, first.deviceToken);
assert.equal(invite.phase, "requested");
await api("POST", "/guardian-invites/issue", { id: invite.id }, owner.token, 403);
await api("POST", "/guardian-invites/issue", { id: invite.id }, second.deviceToken, 409);
const { code } = await api("POST", "/guardian-invites/issue", { id: invite.id }, first.deviceToken);
const fingerprint = createHash("sha256").update(`${first.signPub}.${first.encPub}`).digest("hex");
const qr = { familyId, deviceId: first.deviceId, code, fingerprint };
await api("POST", "/guardian-invites/claim", { ...qr, fingerprint: "wrong", mac: "proof" }, guest.token, 400);
await api("POST", "/guardian-invites/claim", { ...qr, mac: "proof" }, guest.token);
await api("POST", "/guardian-invites/claim", { ...qr, mac: "proof" }, stranger.token, 409);
assert.equal((await api("POST", "/guardian-invites/finish", qr, guest.token)).keyList, null);
await api("GET", "/family", undefined, guest.token, 409);

const claimed = (await api("GET", "/guardian-invites/pending", undefined, first.deviceToken)).invite.claim;
const roster = ["mimamori-keylist-v1", "version=1", ...[...ownerRoster.members, claimed]
  .map((m) => `member=${m.id}|${m.kind}|${m.name}|${m.signPub}|${m.encPub}|${m.callOrder}`)].join("\n");
const signature = sign("sha256", Buffer.from(roster), first.privateKey).toString("base64");
const approval = { id: invite.id, version: 1, roster, signature, mirrorVersion: 1, mirror: "guest-first-mirror" };
await api("POST", "/guardian-invites/approve", approval, owner.token, 403);
await api("POST", "/guardian-invites/approve", approval, second.deviceToken, 409);
await api("POST", "/guardian-invites/approve", { ...approval, signature: "invalid" }, first.deviceToken, 409);
await api("POST", "/guardian-invites/approve", approval, first.deviceToken);
assert.equal((await api("POST", "/guardian-invites/finish", qr, guest.token)).keyList.body, roster);
await api("POST", "/guardian-invites/finish", qr, stranger.token, 409);
const guestRoster = await api("GET", "/family", undefined, guest.token);
assert.deepEqual(guestRoster.deviceIds, [first.deviceId]);
assert.deepEqual(guestRoster.members.filter(({ kind }) => kind === "device").map(({ id }) => id), [first.deviceId]);
assert.equal(guestRoster.keyList, null);
assert.equal(guestRoster.keyListVersion, 1);
assert.equal(JSON.stringify(guestRoster).includes(second.deviceId), false);
assert.equal(JSON.stringify(guestRoster).includes("Second"), false);
assert.equal((await api("GET", "/key-list", undefined, guest.token)).keyList, null);
assert.equal((await api("GET", "/key-list", undefined, owner.token)).keyList.body, roster);
assert.equal(guestRoster.canEnrollDevice, false);
assert.equal((await api("GET", "/config?deviceId=" + first.deviceId, undefined, guest.token)).config.sealedForParent, "guest-first-mirror");
await api("GET", "/device-state?deviceId=" + second.deviceId, undefined, guest.token, 403);
await api("GET", "/locations?deviceId=" + second.deviceId, undefined, guest.token, 403);
await api("POST", "/maintenance", { deviceId: second.deviceId, sealedRequest: "denied" }, guest.token, 403);
await api("POST", "/calls", { to: second.deviceId, sealedOffer: "denied" }, guest.token, 403);
await api("POST", "/guardian-invites/request", { deviceId: second.deviceId }, guest.token, 409);
await api("POST", "/pairing/claim", { code: "arbitrary" }, guest.token, 403);
assert.equal((await api("PUT", "/key-list", { version: 2, body: roster.replace("version=1", "version=2"), signatures: "[]" },
  guest.token)).ok, false);
assert.equal((await api("GET", "/family", undefined, second.deviceToken)).guardianIds.includes(guest.parentId), false);
assert.equal((await api("GET", "/family", undefined, first.deviceToken)).guardianIds.includes(guest.parentId), true);
console.log("PASS child-scoped enrollment, device approval, one-use invitation, per-child configuration");

await api("PUT", "/profile/name", { parentId: owner.parentId, name: "Impostor" }, guest.token, 400);
await api("PUT", "/profile/name", { name: "Impostor" }, first.deviceToken, 403);
await api("PUT", "/profile/name", { name: "  " }, owner.token, 400);
await api("PUT", "/profile/name", { name: "保護者 A" }, owner.token);
await api("PUT", "/profile/name", { name: "保護者 B" }, guest.token);
await api("PUT", "/device-name", { deviceId: first.deviceId, name: "Aoi" }, first.deviceToken, 403);
await api("PUT", "/device-name", { deviceId: second.deviceId, name: "Sora" }, guest.token, 403);
await api("PUT", "/device-name", { deviceId: guest.parentId, name: "Impostor" }, owner.token, 403);
await api("PUT", "/device-name", { deviceId: first.deviceId, name: "Aoi" }, owner.token);
assert.equal((await api("GET", "/family", undefined, guest.token)).displayNames[first.deviceId], "Aoi");
await api("PUT", "/device-name", { deviceId: first.deviceId, name: "あおい" }, guest.token);
assert.equal((await api("GET", "/family", undefined, owner.token)).displayNames[first.deviceId], "あおい");
const sharedNames = (await api("GET", "/family", undefined, first.deviceToken)).displayNames;
assert.equal(sharedNames[owner.parentId], "保護者 A");
assert.equal(sharedNames[guest.parentId], "保護者 B");
assert.equal(sharedNames[first.deviceId], "あおい");
const siblingNames = (await api("GET", "/family", undefined, second.deviceToken)).displayNames;
assert.equal(siblingNames[guest.parentId], undefined);
assert.equal(siblingNames[second.deviceId], "Second");
assert.equal((await api("GET", "/family", undefined, guest.token)).displayNames[second.deviceId], undefined);
assert.equal((await api("GET", "/family", undefined, owner.token)).keyList.body, roster);
assert.equal((await login("owner")).name, "保護者 A");
await api("PUT", "/profile/name", { name: "Familyless" }, stranger.token);
assert.equal((await login("stranger")).name, "Familyless");
console.log("PASS shared child display names, guardian self-edit, and rename authorization");

const avatar = (profileId, label) => ({ profileId, digest: createHash("sha256").update(label).digest("hex") });
const ownerAvatar = avatar(owner.parentId, "owner thumbnail");
const guestAvatar = avatar(guest.parentId, "guest thumbnail");
const firstAvatar = avatar(first.deviceId, "first child thumbnail");
const secondAvatar = avatar(second.deviceId, "second child thumbnail");
await api("PUT", "/profile/avatar", ownerAvatar, guest.token, 403);
await api("PUT", "/profile/avatar", firstAvatar, first.deviceToken, 403);
await api("PUT", "/profile/avatar", secondAvatar, guest.token, 403);
await api("PUT", "/profile/avatar", { ...firstAvatar, digest: "photo bytes" }, owner.token, 400);
await api("PUT", "/profile/avatar", firstAvatar, guest.token);
await api("PUT", "/profile/avatar", secondAvatar, owner.token);
await api("PUT", "/profile/avatar", ownerAvatar, owner.token);
await api("PUT", "/profile/avatar", guestAvatar, guest.token);
const avatarIndex = (...avatars) => Object.fromEntries(avatars.map(({ profileId, digest }) => [profileId, digest]));
const expectedFirstAvatars = avatarIndex(firstAvatar, ownerAvatar, guestAvatar);
assert.deepEqual((await api("GET", "/family", undefined, first.deviceToken)).avatars, expectedFirstAvatars);
assert.deepEqual((await api("GET", "/family", undefined, second.deviceToken)).avatars, avatarIndex(secondAvatar, ownerAvatar));
assert.deepEqual((await api("GET", "/family", undefined, guest.token)).avatars, expectedFirstAvatars);
assert.deepEqual((await api("POST", "/heartbeat", { battery: 80 }, first.deviceToken)).avatars, expectedFirstAvatars);

async function avatarSocket(token) {
  const url = new URL("/ws", base);
  url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
  url.searchParams.set("token", token);
  const socket = new WebSocket(url);
  const frames = [];
  socket.addEventListener("message", ({ data }) => frames.push(JSON.parse(data)));
  await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(Error("avatar socket timeout")), 3000);
    socket.addEventListener("open", () => { clearTimeout(timeout); resolve(); }, { once: true });
    socket.addEventListener("error", () => { clearTimeout(timeout); reject(Error("avatar socket error")); }, { once: true });
  });
  return { socket, frames, send: (message) => socket.send(JSON.stringify(message)) };
}

const ownerWs = await avatarSocket(owner.token);
const guestWs = await avatarSocket(guest.token);
const childWs = await avatarSocket(first.deviceToken);
const siblingWs = await avatarSocket(second.deviceToken);
const avatarSockets = [ownerWs, guestWs, childWs, siblingWs];
async function frameSeen(connection, predicate) {
  for (let attempt = 0; attempt < 50; attempt++) {
    const frame = connection.frames.find(predicate);
    if (frame) return frame;
    await new Promise((resolve) => setTimeout(resolve, 20));
  }
  assert.fail("Expected a relayed WebSocket frame");
}
try {
  siblingWs.send({ type: "avatar.request", ...guestAvatar });
  childWs.send({ type: "avatar.request", ...guestAvatar, from: second.deviceId });
  const relayedRequest = await frameSeen(guestWs, (frame) => frame.type === "avatar.request");
  assert.deepEqual(relayedRequest, { type: "avatar.request", ...guestAvatar, from: first.deviceId });
  const response = { type: "avatar.payload", ...guestAvatar, sealed: "fake-ciphertext" };
  guestWs.send({ ...response, to: second.deviceId });
  guestWs.send({ ...response, to: first.deviceId });
  const relayedResponse = await frameSeen(childWs, (frame) => frame.type === "avatar.payload");
  assert.deepEqual(relayedResponse, { ...response, from: guest.parentId });
  assert.equal(siblingWs.frames.some((frame) => frame.type?.startsWith("avatar.")), false);

  childWs.socket.close();
  await new Promise((resolve) => childWs.socket.addEventListener("close", resolve, { once: true }));
  const returningChild = await avatarSocket(first.deviceToken);
  avatarSockets.push(returningChild);
  returningChild.send({ type: "ping" });
  await frameSeen(returningChild, (frame) => frame.type === "pong");
  assert.equal(returningChild.frames.some((frame) => frame.type === "avatar.payload"), false);
} finally {
  for (const { socket } of avatarSockets) socket.close();
}
console.log("PASS avatar permissions, scoped relay, and no payload replay on reconnect");

const statePath = "/device-state?deviceId=" + first.deviceId;
assert.equal((await api("GET", statePath, undefined, guest.token)).state.schoolLocked, null);
await api("POST", "/heartbeat", {
  battery: 80, mode: "kiosk", ringerMode: "vibrate", appliedConfigVersion: 2, schoolLocked: true,
}, first.deviceToken);
await api("POST", "/heartbeat", {
  battery: 80, mode: "kiosk", ringerMode: "normal", appliedConfigVersion: 1, schoolLocked: false,
}, first.deviceToken);
await api("POST", "/heartbeat", { battery: 80, mode: "kiosk" }, first.deviceToken);
const reported = (await api("GET", statePath, undefined, guest.token)).state;
assert.equal(reported.ringerMode, "vibrate");
assert.equal(reported.appliedConfigVersion, 2);
assert.equal(reported.schoolLocked, true);
assert.equal(reported.schoolLockConfigVersion, 2);
await api("POST", "/heartbeat", { schoolLocked: false, appliedConfigVersion: 3 }, first.deviceToken);
const unlocked = (await api("GET", statePath, undefined, guest.token)).state;
assert.equal(unlocked.schoolLocked, false);
assert.equal(unlocked.schoolLockConfigVersion, 3);
assert.equal(unlocked.ringerMode, "vibrate");
await api("GET", statePath, undefined, stranger.token, 409);
console.log("PASS device settings reports are scoped and older or legacy heartbeats preserve the latest result");

const note1 = { deviceId: first.deviceId, id: randomUUID(), sealed: "FIRST_SEALED" };
const note2 = { ...note1, id: randomUUID(), sealed: "SECOND_SEALED" };
await api("POST", "/guardian-messages", note1, first.deviceToken, 403);
await api("POST", "/guardian-messages", { ...note1, deviceId: second.deviceId }, guest.token, 403);
await api("GET", "/guardian-messages", undefined, owner.token, 403);
await api("POST", "/guardian-messages", note1, owner.token);
await api("POST", "/guardian-messages", note2, owner.token);
await api("POST", "/guardian-messages/ack", { parentId: owner.parentId, id: note1.id }, first.deviceToken);
await api("POST", "/guardian-messages/ack", { parentId: owner.parentId, id: note2.id }, second.deviceToken);
assert.deepEqual((await api("GET", "/guardian-messages", undefined, first.deviceToken)).messages,
  [{ id: note2.id, parentId: owner.parentId, sealed: note2.sealed }]);
assert.deepEqual((await api("GET", "/guardian-messages", undefined, second.deviceToken)).messages, []);
await api("POST", "/guardian-messages/ack", { parentId: owner.parentId, id: note2.id }, first.deviceToken);
assert.deepEqual((await api("GET", "/guardian-messages", undefined, first.deviceToken)).messages, []);
console.log("PASS guardian messages are scoped, replace a sender's prior message, and acknowledge only the exact recipient and message");

const day = 24 * 60 * 60 * 1000;
const now = Date.now();
const locationPayload = (kind, measuredAt, text) => ({ kind, measuredAt, sealedByParent: { [owner.parentId]: text } });
for (const kind of ["hourly", "screen_on", "last", "live"]) {
  assert.equal((await api("POST", "/locations", locationPayload(kind, now - day - 1, "OLD"), first.deviceToken)).saved, false);
}
assert.equal((await api("POST", "/locations", locationPayload("last", now + day, "FUTURE"), first.deviceToken)).saved, false);
await api("POST", "/heartbeat", { lastFixMeasuredAt: now - day, lastFixSealedByParent: { [owner.parentId]: "OLD" } }, first.deviceToken);
const shortLived = await api("POST", "/locations", locationPayload("hourly", now - day + 2500, "EXPIRING"), first.deviceToken);
assert.equal(shortLived.saved, true);
assert.equal((await api("POST", "/locations", locationPayload("screen_on", now, "RECENT"), first.deviceToken)).saved, true);
await new Promise((resolve) => setTimeout(resolve, Math.max(0, now + 2600 - Date.now())));
assert.deepEqual((await api("GET", "/locations?deviceId=" + first.deviceId, undefined, owner.token)).locations.map((fix) => fix.sealed),
  ["RECENT"]);
console.log("PASS locations expire after 24 hours across all types and stale heartbeat fixes are discarded");

const oldCall = await api("POST", "/calls", { to: owner.parentId, sealedOffer: "old" }, first.deviceToken);
assert.equal((await api("GET", "/calls/" + oldCall.callId, undefined, owner.token)).state, "ringing");
await api("GET", "/calls/" + oldCall.callId, undefined, guest.token, 404);
await api("POST", "/calls/" + oldCall.callId + "/end", {}, guest.token, 404);
await api("POST", "/calls/" + oldCall.callId + "/end", { reject: true }, owner.token);
assert.equal((await api("GET", "/calls/" + oldCall.callId, undefined, first.deviceToken)).state, "ended");
const freshCall = await api("POST", "/calls", { to: first.deviceId, sealedOffer: "fresh" }, owner.token);
await api("POST", "/calls/" + oldCall.callId + "/end", { reject: true }, owner.token);
assert.equal((await api("GET", "/calls/" + freshCall.callId, undefined, owner.token)).state, "ringing");
await api("POST", "/calls/" + freshCall.callId + "/end", {}, owner.token);
console.log("PASS call state and idempotent REST hangup are scoped to participants and do not end newer calls");


async function leaveRequest(parent, deviceId, signedMembers = []) {
  const plan = await api("GET", "/device-guardian?deviceId=" + deviceId, undefined, parent.token);
  const family = await api("GET", "/family", undefined, parent.token);
  const members = [...new Map([...signedMembers, ...family.members].map((member) => [member.id, member])).values()];
  const roster = ["mimamori-keylist-v1", "version=" + plan.version, ...members
    .filter((member) => plan.memberIds.includes(member.id))
    .map((m) => `member=${m.id}|${m.kind}|${m.name}|${m.signPub}|${m.encPub}|${m.callOrder}`)].join("\n");
  return { deviceId, version: plan.version, roster, signature: sign("sha256", Buffer.from(roster), parent.privateKey).toString("base64") };
}
await api("GET", "/device-guardian?deviceId=" + second.deviceId, undefined, guest.token, 403);
await api("GET", "/device-guardian?deviceId=" + first.deviceId, undefined, first.deviceToken, 403);
const departure = await leaveRequest(owner, first.deviceId);
await api("DELETE", "/device-guardian", { ...departure, signature: "invalid" }, owner.token, 409);
await api("DELETE", "/device-guardian", departure, first.deviceToken, 403);
await api("POST", "/guardian-messages", { ...note1, id: randomUUID() }, owner.token);
assert.equal((await api("DELETE", "/device-guardian", departure, owner.token)).familyId, familyId);
const afterOwnerLeaves = await api("GET", "/family", undefined, owner.token);
assert.deepEqual(afterOwnerLeaves.deviceIds, [second.deviceId]);
assert.equal(afterOwnerLeaves.keyList, null);
assert.equal(JSON.stringify(afterOwnerLeaves).includes(first.deviceId), false);
assert.equal(JSON.stringify(afterOwnerLeaves).includes("あおい"), false);
assert.deepEqual((await api("GET", "/family", undefined, first.deviceToken)).guardianIds, [guest.parentId]);
assert.deepEqual((await api("GET", "/family", undefined, first.deviceToken)).avatars, avatarIndex(firstAvatar, guestAvatar));
assert.deepEqual((await api("GET", "/guardian-messages", undefined, first.deviceToken)).messages, []);
await api("GET", "/locations?deviceId=" + first.deviceId, undefined, owner.token, 403);
await api("PUT", "/device-name", { deviceId: first.deviceId, name: "Denied" }, owner.token, 403);
await api("POST", "/calls", { to: first.deviceId, sealedOffer: "denied" }, owner.token, 403);
assert.equal((await api("POST", "/locations", locationPayload("last", Date.now(), "stale departed recipient"), first.deviceToken)).saved, false);

// The guest already verified and saved this roster when the child approved the invitation.
assert.equal((await api("DELETE", "/device-guardian", await leaveRequest(guest, first.deviceId, ownerRoster.members),
  guest.token)).familyId, null);
await api("GET", "/family", undefined, first.deviceToken, 401);
await api("POST", "/heartbeat", { battery: 88 }, first.deviceToken, 401);
await api("GET", "/family", undefined, guest.token, 409);
const remainingRoster = await api("GET", "/family", undefined, owner.token);
assert.equal(remainingRoster.keyList.body.includes(first.deviceId), false);
assert.equal(remainingRoster.keyList.body.includes(guest.parentId), false);
assert.equal(remainingRoster.members.some(({ id }) => id === first.deviceId || id === guest.parentId), false);
assert.deepEqual(remainingRoster.deviceIds, [second.deviceId]);
await api("POST", "/pairing", { deviceId: first.deviceId, deviceName: "Re-enrollment", signPub: first.signPub, encPub: first.encPub });
assert.equal((await login("candidate")).name, "保護者 B");
console.log("PASS guardian departure preserves other links, revokes access and last-device credentials, and allows fresh pairing");

const finalDeparture = await leaveRequest(owner, second.deviceId);
assert.equal(finalDeparture.roster.split("\n").length, 2);
assert.equal((await api("DELETE", "/device-guardian", finalDeparture, owner.token)).familyId, null);
await api("GET", "/family", undefined, second.deviceToken, 401);
await api("GET", "/family", undefined, owner.token, 409);
assert.notEqual((await api("POST", "/families", {}, owner.token)).familyId, familyId);
assert.equal((await login("owner")).name, "保護者 A");
console.log("PASS the last relationship can remove an entire family and preserve the guardian's personal account");

const original = await login("recovery-owner");
const recoveryFamily = (await api("POST", "/families", {}, original.token)).familyId;
const recoveryChild = await pair(original, "Recovery child");
const childRoster = (version, parentKeys) => ["mimamori-keylist-v1", "version=" + version,
  `member=${original.parentId}|parent|Original|${parentKeys.signPub}|${parentKeys.encPub}|0`,
  `member=${recoveryChild.deviceId}|device|Recovery child|${recoveryChild.signPub}|${recoveryChild.encPub}|0`,
].join("\n");
const initialRecoveryRoster = childRoster(1, loginKeys.get("recovery-owner"));
assert.equal((await api("PUT", "/key-list", {
  version: 1, body: initialRecoveryRoster,
  signatures: JSON.stringify([{ by: original.parentId, sig: sign("sha256", Buffer.from(initialRecoveryRoster), original.privateKey).toString("base64") }]),
}, original.token)).ok, true);

const childPreviewSocket = await avatarSocket(recoveryChild.deviceToken);
const parentPreviewSocket = await avatarSocket(original.token);
try {
  const { callId } = await api("POST", "/calls", { to: original.parentId, sealedOffer: "signed child offer" }, recoveryChild.deviceToken);
  await frameSeen(parentPreviewSocket, (frame) => frame.callId === callId && frame.type === "call.offer");
  parentPreviewSocket.send({ type: "call.preview-answer", callId, sealed: "preview SDP" });
  await frameSeen(childPreviewSocket, (frame) => frame.callId === callId && frame.type === "call.preview-answer");
  assert.equal((await api("GET", "/calls/" + callId, undefined, original.token)).state, "ringing");
  parentPreviewSocket.send({ type: "call.answer", callId, sealed: "consented SDP" });
  await frameSeen(childPreviewSocket, (frame) => frame.callId === callId && frame.type === "call.answer");
  assert.equal((await api("GET", "/calls/" + callId, undefined, original.token)).state, "accepted");
  await api("POST", "/calls/" + callId + "/end", {}, original.token);
  const reverse = await api("POST", "/calls", { to: recoveryChild.deviceId, sealedOffer: "parent call" }, original.token);
  childPreviewSocket.send({ type: "call.preview-answer", callId: reverse.callId, sealed: "not allowed" });
  childPreviewSocket.send({ type: "ping" });
  await frameSeen(childPreviewSocket, (frame) => frame.type === "pong");
  assert.equal(parentPreviewSocket.frames.some((frame) => frame.callId === reverse.callId && frame.type === "call.preview-answer"), false);
  await api("POST", "/calls/" + reverse.callId + "/end", {}, original.token);
} finally {
  childPreviewSocket.socket.close();
  parentPreviewSocket.socket.close();
}
console.log("PASS preview is child-to-guardian and requires explicit answer to leave ringing state");

const newKeys = makeKeys();
const reinstalled = await api("POST", "/auth/dev", {
  name: `recovery-owner-${suffix}`, signPub: newKeys.signPub, encPub: newKeys.encPub,
});
assert.equal(reinstalled.parentId, original.parentId);
const beforeRecovery = await api("GET", "/family", undefined, reinstalled.token);
assert.deepEqual(beforeRecovery.recoveryDevices, [{ id: recoveryChild.deviceId, name: "Recovery child" }]);
assert.equal(beforeRecovery.keyList, undefined);
await api("GET", "/locations?deviceId=" + recoveryChild.deviceId, undefined, reinstalled.token, 403);
await api("POST", "/calls", { to: recoveryChild.deviceId, sealedOffer: "denied" }, reinstalled.token, 403);
await api("POST", "/guardian-invites/recover", { deviceId: recoveryChild.deviceId }, original.token, 403);
await api("POST", "/guardian-invites/recover", { deviceId: recoveryChild.deviceId }, reinstalled.token);
const recovery = (await api("GET", "/guardian-invites/pending", undefined, recoveryChild.deviceToken)).invite;
assert.equal(recovery.isRecovery, true);
assert.deepEqual((await api("GET", "/family", undefined, original.token)).deviceIds, [recoveryChild.deviceId]);
const recoveryCode = (await api("POST", "/guardian-invites/issue", { id: recovery.id }, recoveryChild.deviceToken)).code;
const recoveryQr = {
  familyId: recoveryFamily, deviceId: recoveryChild.deviceId, code: recoveryCode,
  fingerprint: createHash("sha256").update(`${recoveryChild.signPub}.${recoveryChild.encPub}`).digest("hex"),
};
await api("POST", "/guardian-invites/claim", { ...recoveryQr, mac: "proof" }, stranger.token, 409);
await api("POST", "/guardian-invites/claim", { ...recoveryQr, mac: "proof" }, original.token, 409);
await api("POST", "/guardian-invites/claim", { ...recoveryQr, mac: "proof" }, reinstalled.token);
const rotated = childRoster(2, newKeys);
const rotateApproval = { id: recovery.id, version: 2, roster: rotated,
  signature: sign("sha256", Buffer.from(rotated), recoveryChild.privateKey).toString("base64") };
await api("POST", "/guardian-invites/approve", rotateApproval, reinstalled.token, 403);
assert.equal((await api("POST", "/guardian-invites/finish", recoveryQr, reinstalled.token)).keyList, null);
await api("POST", "/guardian-invites/approve", { ...rotateApproval, signature: "bad" }, recoveryChild.deviceToken, 409);
await api("POST", "/guardian-invites/approve", rotateApproval, recoveryChild.deviceToken);
assert.equal((await api("POST", "/guardian-invites/finish", recoveryQr, reinstalled.token)).keyList.body, rotated);
await api("POST", "/guardian-invites/finish", recoveryQr, original.token, 409);
await api("POST", "/calls", { to: recoveryChild.deviceId, sealedOffer: "old credentials" }, original.token, 403);
assert.deepEqual((await api("GET", "/family", undefined, reinstalled.token)).deviceIds, [recoveryChild.deviceId]);
assert.deepEqual((await api("GET", "/family", undefined, recoveryChild.deviceToken)).guardianIds, [original.parentId]);
console.log("PASS reinstall recovery requires the original account, local QR, and child-signed approval, then revokes the old keys");

await api("DELETE", "/profile/account", undefined, recoveryChild.deviceToken, 403);
await api("DELETE", "/profile/account", undefined, reinstalled.token, 409);
assert.deepEqual((await api("GET", "/family", undefined, reinstalled.token)).deviceIds, [recoveryChild.deviceId]);
const emptyGuardian = await login("empty-account-deletion");
await api("POST", "/families", {}, emptyGuardian.token);
assert.deepEqual((await api("GET", "/family", undefined, emptyGuardian.token)).deviceIds, []);
await api("PUT", "/profile/avatar", avatar(emptyGuardian.parentId, "delete this metadata"), emptyGuardian.token);
await api("DELETE", "/profile/account", undefined, emptyGuardian.token);
await api("GET", "/family", undefined, emptyGuardian.token, 401);
await api("PUT", "/profile/name", { name: "revoked token" }, emptyGuardian.token, 401);
await api("POST", "/families", {}, emptyGuardian.token, 401);
const sameGoogleAccount = await login("empty-account-deletion");
assert.notEqual(sameGoogleAccount.parentId, emptyGuardian.parentId);
assert.equal(sameGoogleAccount.familyId, null);
await api("DELETE", "/profile/account", undefined, sameGoogleAccount.token);
await api("GET", "/family", undefined, sameGoogleAccount.token, 401);
console.log("PASS deletion is unavailable with managed children and revokes both empty-family and familyless accounts");

const installationA = randomUUID();
const installationB = randomUUID();
const installLogin = (name, installationId, keys, label) => api("POST", "/auth/dev", {
  name: `${name}-${suffix}`, installationId, label, signPub: keys.signPub, encPub: keys.encPub,
});
const enrolled = await api("POST", "/guardian-devices/migrate", {
  installationId: installationA, label: "Phone A",
  proof: sign("sha256", Buffer.from("guardian-migrate:" + installationA), newKeys.privateKey).toString("base64"),
}, reinstalled.token);
await api("GET", "/guardian-devices/session", undefined, reinstalled.token, 401);
const pending = await installLogin("recovery-owner", installationB, makeKeys(), "Phone B");
assert.equal((await api("GET", "/guardian-devices/session", undefined, pending.token)).active, false);
assert.equal((await api("DELETE", `/guardian-devices/${installationA}`, undefined, enrolled.token, 409)).error,
  "last_guardian_device");
await api("GET", "/locations?deviceId=" + recoveryChild.deviceId, undefined, pending.token, 403);
const link = await api("POST", "/guardian-devices/link", {}, pending.token);
assert.equal((await api("GET", "/guardian-devices/link", undefined, pending.token)).sealed, null);
const pendingKeys = JSON.parse(Buffer.from(pending.token.split(".")[1], "base64url"));
await api("POST", "/guardian-devices/approve", { code: link.code, encPub: newKeys.encPub, sealed: "capsule" },
  enrolled.token, 409);
await api("POST", "/guardian-devices/approve", { code: link.code, encPub: pendingKeys.encPub, sealed: "capsule" }, enrolled.token);
assert.equal((await api("GET", "/guardian-devices/link", undefined, pending.token)).sealed, "capsule");
const activate = {
  code: link.code, signPub: newKeys.signPub, encPub: newKeys.encPub,
  proof: sign("sha256", Buffer.from(`guardian-link:${installationB}:${link.code}`), newKeys.privateKey).toString("base64"),
};
await api("POST", "/guardian-devices/activate", { ...activate, proof: "invalid" }, pending.token, 403);
const linked = await api("POST", "/guardian-devices/activate", activate, pending.token);
const retryLink = await api("POST", "/guardian-devices/activate", activate, pending.token);
assert.equal((await api("GET", "/guardian-devices/session", undefined, retryLink.token)).active, true);
assert.deepEqual((await api("GET", "/guardian-devices", undefined, linked.token)).devices.map(({ label }) => label), ["Phone A", "Phone B"]);
assert.deepEqual((await api("GET", "/family", undefined, linked.token)).deviceIds, [recoveryChild.deviceId]);

const caller = await avatarSocket(recoveryChild.deviceToken);
const phoneA = await avatarSocket(enrolled.token);
const phoneB = await avatarSocket(linked.token);
try {
  const { callId, parallel } = await api("POST", "/calls", { to: original.parentId, sealedOffer: "same encrypted offer" },
    recoveryChild.deviceToken);
  assert.equal(parallel, true);
  await frameSeen(phoneA, (frame) => frame.type === "call.offer" && frame.callId === callId && frame.parallel);
  await frameSeen(phoneB, (frame) => frame.type === "call.offer" && frame.callId === callId && frame.parallel);
  const preview = { type: "call.preview-frame", callId, sealed: "encrypted preview" };
  phoneA.send({ ...preview, sealed: "wrong direction" });
  phoneA.send({ type: "ping" });
  await frameSeen(phoneA, (frame) => frame.type === "pong");
  caller.send({ ...preview, sealed: "x".repeat(96_000) });
  caller.send(preview);
  for (const phone of [phoneA, phoneB]) {
    const frame = await frameSeen(phone, (frame) => frame.type === preview.type && frame.callId === callId);
    assert.deepEqual(frame, { ...preview, from: recoveryChild.deviceId });
  }
  assert.equal(caller.frames.some((frame) => frame.type === preview.type), false);
  assert.equal((await api("GET", `/calls/${callId}`, undefined, linked.token)).state, "ringing");
  phoneB.send({ type: "call.answer", callId, sealed: "winning answer" });
  await frameSeen(caller, (frame) => frame.type === "call.answer" && frame.sealed === "winning answer");
  await frameSeen(phoneA, (frame) => frame.type === "call.answered_elsewhere" && frame.callId === callId);
  // Wait out the rate limit so this verifies that accepted calls cannot relay previews.
  await new Promise((resolve) => setTimeout(resolve, 750));
  caller.send({ ...preview, sealed: "preview after answer" });
  caller.send({ type: "call.ice", callId, sealed: "ICE after answer" });
  await frameSeen(phoneB, (frame) => frame.sealed === "ICE after answer");
  assert.equal(phoneB.frames.some((frame) => frame.sealed === "preview after answer"), false);
  phoneA.send({ type: "call.answer", callId, sealed: "late answer" });
  await api("POST", `/calls/${callId}/end`, { reject: true }, enrolled.token);
  assert.equal((await api("GET", `/calls/${callId}`, undefined, enrolled.token)).state, "ended");
  assert.equal((await api("GET", `/calls/${callId}`, undefined, linked.token)).state, "accepted");
  await api("POST", `/calls/${callId}/end`, { reject: true }, linked.token);
  assert.equal((await api("GET", `/calls/${callId}`, undefined, linked.token)).state, "accepted");
  assert.equal(caller.frames.some((frame) => frame.sealed === "late answer"), false);
  await api("POST", `/calls/${callId}/end`, {}, linked.token);

  const declineCall = async (overWebSocket) => {
    const { callId: id } = await api("POST", "/calls", { to: original.parentId, sealedOffer: "offer to decline" },
      recoveryChild.deviceToken);
    await frameSeen(phoneA, (frame) => frame.type === "call.offer" && frame.callId === id);
    await frameSeen(phoneB, (frame) => frame.type === "call.offer" && frame.callId === id);
    if (overWebSocket) {
      phoneA.send({ type: "call.reject", callId: id });
    } else {
      await api("POST", `/calls/${id}/end`, { reject: true }, enrolled.token);
    }
    await frameSeen(caller, (frame) => frame.type === "call.reject" && frame.callId === id);
    await frameSeen(phoneB, (frame) => frame.type === "call.end" && frame.callId === id);
    phoneB.send({ type: "call.answer", callId: id, sealed: "answer after rejection" });
    assert.equal((await api("GET", `/calls/${id}`, undefined, linked.token)).state, "ended");
    assert.equal((await api("GET", `/calls/${id}`, undefined, recoveryChild.deviceToken)).state, "ended");
    assert.equal(caller.frames.some((frame) => frame.callId === id && frame.type === "call.answer"), false);
  };
  await declineCall(false);
  await declineCall(true);

  const { callId: busyId } = await api("POST", "/calls", { to: original.parentId, sealedOffer: "offer while busy" },
    recoveryChild.deviceToken);
  await api("POST", `/calls/${busyId}/end`, { reject: true, busy: true }, enrolled.token);
  assert.equal((await api("GET", `/calls/${busyId}`, undefined, enrolled.token)).state, "ended");
  assert.equal((await api("GET", `/calls/${busyId}`, undefined, linked.token)).state, "ringing");
  caller.send({ ...preview, callId: busyId });
  caller.send({ type: "call.ice", callId: busyId, sealed: "ringing ICE after preview" });
  await frameSeen(phoneB, (frame) => frame.type === preview.type && frame.callId === busyId);
  await frameSeen(phoneA, (frame) => frame.sealed === "ringing ICE after preview");
  assert.equal(phoneA.frames.some((frame) => frame.type === preview.type && frame.callId === busyId), false);
  phoneB.send({ type: "call.answer", callId: busyId, sealed: "answer from available device" });
  await frameSeen(caller, (frame) => frame.type === "call.answer" && frame.callId === busyId);
  await api("POST", `/calls/${busyId}/end`, {}, linked.token);

  await api("DELETE", `/guardian-devices/${installationA}`, undefined, linked.token);
  await frameSeen(phoneA, (frame) => frame.type === "guardian.device_unlinked");
  await api("GET", "/guardian-devices/session", undefined, enrolled.token, 401);
  assert.deepEqual((await api("GET", "/guardian-devices", undefined, linked.token)).devices.map(({ id }) => id),
    [installationB]);
} finally {
  caller.socket.close();
  phoneA.socket.close();
  phoneB.socket.close();
}
console.log("PASS same-account installations ring together, settle on the first answer or decline, and revoke deleted device sessions");

assert.equal((await api("DELETE", `/guardian-devices/${installationB}`, undefined, linked.token, 409)).error,
  "last_guardian_device");
assert.equal((await api("GET", "/guardian-devices/session", undefined, linked.token)).active, true);
// Treat Phone B as lost: its installation is still registered, but cannot approve a replacement.
const replacementKeys = makeKeys();
const replacementId = randomUUID();
const replacement = await installLogin("recovery-owner", replacementId, replacementKeys, "Replacement");
assert.equal((await api("GET", "/guardian-devices/session", undefined, replacement.token)).active, false);
await api("POST", "/guardian-invites/recover", { deviceId: recoveryChild.deviceId }, replacement.token);
const replacementInvite = (await api("GET", "/guardian-invites/pending", undefined, recoveryChild.deviceToken)).invite;
const { code: replacementCode } = await api("POST", "/guardian-invites/issue", { id: replacementInvite.id },
  recoveryChild.deviceToken);
const replacementQr = { ...recoveryQr, code: replacementCode };
await api("POST", "/guardian-invites/claim", { ...replacementQr, mac: "proof" }, replacement.token);
const replacementRoster = childRoster(3, replacementKeys);
await api("POST", "/guardian-invites/approve", {
  id: replacementInvite.id, version: 3, roster: replacementRoster,
  signature: sign("sha256", Buffer.from(replacementRoster), recoveryChild.privateKey).toString("base64"),
}, recoveryChild.deviceToken);
await api("POST", "/guardian-invites/finish", replacementQr, replacement.token);
assert.equal((await api("GET", "/guardian-devices/session", undefined, replacement.token)).active, true);
assert.deepEqual((await api("GET", "/family", undefined, replacement.token)).deviceIds, [recoveryChild.deviceId]);
await api("GET", "/guardian-devices/session", undefined, linked.token, 401);
console.log("PASS the last active installation is protected and child-approved recovery can replace a lost phone");

const qrOnlyId = randomUUID();
const qrOnlyCode = randomBytes(32).toString("base64url");
const qrOnlyKeys = makeKeys();
const proofForEnrollment = sign("sha256", Buffer.from(`guardian-enrollment:${qrOnlyId}:${qrOnlyCode}`),
  qrOnlyKeys.privateKey).toString("base64");
const qrOnly = { installationId: qrOnlyId, code: qrOnlyCode, proof: proofForEnrollment };
assert.equal((await api("POST", "/guardian-device-enrollment", qrOnly)).sealed, null);
await api("POST", "/guardian-devices/approve", {
  installationId: qrOnlyId, code: qrOnlyCode, label: "QR phone",
  signPub: qrOnlyKeys.signPub, encPub: qrOnlyKeys.encPub, sealed: "QR capsule",
}, replacement.token);
await api("POST", "/guardian-device-enrollment", { ...qrOnly, proof: "invalid" }, undefined, 403);
assert.equal((await api("POST", "/guardian-device-enrollment", qrOnly)).sealed, "QR capsule");
const qrOnlyLinked = await api("POST", "/guardian-device-enrollment", { ...qrOnly, activation: {
  code: qrOnlyCode, signPub: replacementKeys.signPub, encPub: replacementKeys.encPub,
  proof: sign("sha256", Buffer.from(`guardian-link:${qrOnlyId}:${qrOnlyCode}`), replacementKeys.privateKey).toString("base64"),
} });
assert.equal(qrOnlyLinked.parentId, original.parentId);
assert.deepEqual((await api("GET", "/family", undefined, qrOnlyLinked.token)).deviceIds, [recoveryChild.deviceId]);
console.log("PASS QR approval securely links an installation without Google credentials on that device");

const competingUnlinks = await Promise.all([[replacementId, replacement.token], [qrOnlyId, qrOnlyLinked.token]]
  .map(([id, token]) => fetch(base + `/guardian-devices/${id}`, {
    method: "DELETE", headers: { Authorization: "Bearer " + token },
  })));
assert.deepEqual(competingUnlinks.map(({ status }) => status).sort(), [200, 409]);
const survivorToken = competingUnlinks[0].status === 409 ? replacement.token : qrOnlyLinked.token;
assert.equal((await api("GET", "/guardian-devices", undefined, survivorToken)).devices.length, 1);
console.log("PASS concurrent unlink requests leave one active guardian installation");

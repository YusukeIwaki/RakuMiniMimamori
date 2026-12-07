import type { Env, Who } from "./env";
import { otaRoute } from "./ota";
import { json, sha256Hex, fingerprint, randomCode, randomToken } from "./env";
import { authenticate, issueParentJwt, verifyGoogleIdToken } from "./auth";
import { iceServers } from "./ice";
import { INVITE_CODE, verifyGuardianRoster } from "./guardian-invite";
import { displayName } from "./display-name";

export { FamilyHub } from "./family-hub";

type HubStub = DurableObjectStub & Record<string, (...args: never[]) => Promise<never>>;

function hub(env: Env, familyId: string): HubStub {
  return env.FAMILY_HUB.get(env.FAMILY_HUB.idFromName(familyId), { locationHint: "apac-ne" }) as unknown as HubStub;
}

async function body<T>(req: Request): Promise<T> {
  return (await req.json()) as T;
}

interface PubKeys { signPub: string; encPub: string }
interface InstallationLogin { installationId?: string; label?: string; proof?: string }
const INSTALLATION_ID = /^[0-9a-f-]{36}$/;
const LINK_TTL_MS = 5 * 60_000;

async function registerInstallation(env: Env, parentId: string, login: InstallationLogin & PubKeys, active: boolean) {
  const { installationId, label, signPub, encPub } = login;
  if (!installationId || !INSTALLATION_ID.test(installationId)) throw new HttpError(400, "invalid_installation");
  const applied = await env.DB.prepare(
    "INSERT INTO guardian_installations (id,parent_id,label,sign_pub,enc_pub,active,created_at) " +
    "SELECT ?,?,?,?,?,CASE WHEN ?=1 AND NOT EXISTS " +
    "(SELECT 1 FROM guardian_installations WHERE parent_id=? AND active=1) " +
    "AND (NOT EXISTS (SELECT 1 FROM guardian_device_accounts WHERE parent_id=?) " +
    "OR NOT EXISTS (SELECT 1 FROM parent_index WHERE parent_id=?)) THEN 1 ELSE 0 END,? WHERE true " +
    "ON CONFLICT(id) DO UPDATE SET label=excluded.label WHERE parent_id=excluded.parent_id " +
    "AND sign_pub=excluded.sign_pub AND enc_pub=excluded.enc_pub",
  ).bind(installationId, parentId, typeof label === "string" && label.trim().slice(0, 80) || "Android",
    signPub, encPub, active ? 1 : 0, parentId, parentId, parentId, Date.now()).run();
  if (!applied.meta.changes) throw new HttpError(409, "different_installation");
  if (active) {
    await env.DB.prepare("INSERT OR IGNORE INTO guardian_device_accounts VALUES (?)").bind(parentId).run();
  }
  return installationId;
}

async function upsertParent(env: Env, sub: string, name: string, pubs: PubKeys): Promise<string> {
  const row = await env.DB.prepare(
    "INSERT INTO parents (oidc_sub, parent_id, name, sign_pub, enc_pub) VALUES (?, ?, ?, ?, ?) " +
    "ON CONFLICT(oidc_sub) DO UPDATE SET " +
    "sign_pub=CASE WHEN EXISTS (SELECT 1 FROM parent_index WHERE parent_id=parents.parent_id) THEN parents.sign_pub ELSE excluded.sign_pub END, " +
    "enc_pub=CASE WHEN EXISTS (SELECT 1 FROM parent_index WHERE parent_id=parents.parent_id) THEN parents.enc_pub ELSE excluded.enc_pub END " +
    "RETURNING parent_id",
  ).bind(sub, crypto.randomUUID(), name, pubs.signPub, pubs.encPub).first<{ parent_id: string }>();
  if (!row) throw new HttpError(500, "parent_account_error");
  return row.parent_id;
}

async function parentRow(env: Env, parentId: string) {
  return env.DB.prepare("SELECT oidc_sub, parent_id, name, sign_pub, enc_pub FROM parents WHERE parent_id = ?")
    .bind(parentId)
    .first<{ oidc_sub: string; parent_id: string; name: string; sign_pub: string; enc_pub: string }>();
}

async function parentDisplayName(env: Env, parentId: string, familyId: string | null | undefined) {
  const current = familyId ? await hub(env, familyId).parentName(parentId as never) as string | null : null;
  return current ?? (await parentRow(env, parentId))?.name;
}

function requireFamily(who: Who): string {
  if (!who.familyId) throw new HttpError(409, "no_family");
  return who.familyId;
}

class HttpError extends Error {
  constructor(public status: number, message: string) { super(message); }
}

export default {
  async fetch(req: Request, env: Env): Promise<Response> {
    try {
      const ota = await otaRoute(req, env);
      if (ota) return ota;
      return await route(req, env);
    } catch (e) {
      if (e instanceof HttpError) return json({ error: e.message }, e.status);
      return json({ error: e instanceof Error ? e.message : "error" }, 500);
    }
  },
};

async function route(req: Request, env: Env): Promise<Response> {
  const url = new URL(req.url);
  const path = url.pathname;
  const method = req.method;

  if (path === "/health") return json({ ok: true, devAuth: env.DEV_AUTH === "1" });
  if (path === "/guardian-device-enrollment" && method === "POST") {
    const b = await body<{ installationId: string; code: string; proof: string; activation?: object }>(req);
    if (typeof b.installationId !== "string" || !INSTALLATION_ID.test(b.installationId) ||
        typeof b.code !== "string" || !INVITE_CODE.test(b.code) || typeof b.proof !== "string") {
      throw new HttpError(400, "invalid_link");
    }
    const row = await env.DB.prepare(
      "SELECT parent_id,sign_pub,sealed FROM guardian_installations WHERE id=? AND active=0 AND link_code=? AND link_expires>? " +
      "UNION ALL SELECT r.parent_id,r.sign_pub,r.sealed FROM guardian_link_receipts r " +
      "JOIN guardian_installations i ON i.id=r.id AND i.active=1 WHERE r.id=? AND r.code=? AND r.expires_at>?",
    ).bind(b.installationId, b.code, Date.now(), b.installationId, b.code, Date.now())
      .first<{ parent_id: string; sign_pub: string; sealed: string | null }>();
    if (!row) return json({ sealed: null });
    if (!await verifyGuardianRoster(`guardian-enrollment:${b.installationId}:${b.code}`, b.proof, row.sign_pub)) {
      throw new HttpError(403, "invalid_link_proof");
    }
    if (!b.activation) return json({ sealed: row.sealed });
    const parent = await parentRow(env, row.parent_id);
    if (!parent || !row.sealed) throw new HttpError(409, "link_expired");
    const index = await env.DB.prepare("SELECT family_id FROM parent_index WHERE parent_id=?")
      .bind(parent.parent_id).first<{ family_id: string }>();
    const result = await guardianDevices("/guardian-devices/activate", "POST", new Request(req.url, {
      method: "POST", body: JSON.stringify(b.activation),
    }), env, {
      kind: "parent", id: parent.parent_id, sub: parent.oidc_sub, familyId: index?.family_id ?? null,
      installationId: b.installationId, installationActive: false,
    });
    const activated = await result.json<{ token: string }>();
    return json({ ...activated, parentId: parent.parent_id, familyId: index?.family_id ?? null, name: parent.name });
  }

  // ---------- 認証 (親) ----------
  if (path === "/auth/dev" && method === "POST") {
    if (env.DEV_AUTH !== "1") throw new HttpError(404, "not_found");
    const b = await body<{ name: string } & PubKeys & InstallationLogin>(req);
    const sub = `dev:${b.name.trim().toLowerCase()}`;
    const parentId = await upsertParent(env, sub, b.name, b);
    const fam = await env.DB.prepare("SELECT family_id FROM parent_index WHERE parent_id = ? LIMIT 1").bind(parentId)
      .first<{ family_id: string }>();
    const installationId = b.installationId ? await registerInstallation(env, parentId, b,
      !fam || await hub(env, fam.family_id).guardianKeyApproved(parentId as never, b.signPub as never, b.encPub as never)) : undefined;
    return json({ token: await issueParentJwt(env, parentId, sub, { signPub: b.signPub, encPub: b.encPub }, installationId), parentId, familyId: fam?.family_id ?? null,
      name: await parentDisplayName(env, parentId, fam?.family_id) });
  }

  if (path === "/auth/google" && method === "POST") {
    const b = await body<{ idToken: string; name?: string } & PubKeys & InstallationLogin>(req);
    if (!b.installationId || !INSTALLATION_ID.test(b.installationId) || typeof b.proof !== "string" ||
        !await verifyGuardianRoster(`guardian-login:${b.installationId}:${b.idToken}`, b.proof, b.signPub)) {
      throw new HttpError(400, "installation_proof_required");
    }
    const verified = await verifyGoogleIdToken(env, b.idToken);
    if (!verified) throw new HttpError(401, "invalid_id_token");
    const parentId = await upsertParent(env, verified.sub, b.name ?? verified.name, b);
    const fam = await env.DB.prepare("SELECT family_id FROM parent_index WHERE parent_id = ? LIMIT 1").bind(parentId)
      .first<{ family_id: string }>();
    const installationId = await registerInstallation(env, parentId, b,
      !fam || await hub(env, fam.family_id).guardianKeyApproved(parentId as never, b.signPub as never, b.encPub as never));
    return json({ token: await issueParentJwt(env, parentId, verified.sub, { signPub: b.signPub, encPub: b.encPub }, installationId), parentId, familyId: fam?.family_id ?? null,
      name: await parentDisplayName(env, parentId, fam?.family_id) });
  }

  // ---------- ペアリング開始 (子ども端末、未認証) ----------
  if (path === "/pairing" && method === "POST") {
    const b = await body<{ deviceId: string; deviceName: string } & PubKeys>(req);
    const existing = await env.DB.prepare("SELECT 1 FROM device_index WHERE device_id = ?").bind(b.deviceId).first();
    if (existing) throw new HttpError(409, "device_already_paired");
    const code = randomCode(8);
    const expiresAt = Date.now() + 15 * 60_000;
    await env.DB.prepare("DELETE FROM pairings WHERE device_id = ?").bind(b.deviceId).run();
    await env.DB.prepare(
      "INSERT INTO pairings (code, device_id, device_name, device_sign_pub, device_enc_pub, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
    ).bind(code, b.deviceId, b.deviceName, b.signPub, b.encPub, expiresAt).run();
    return json({ code, expiresAt, fingerprint: await fingerprint(b.signPub, b.encPub) });
  }

  if (path === "/pairing/status" && method === "GET") return pairingStatus(url, env);

  // ---------- 以降は認証必須 ----------
  const who = await authenticate(req, env, path === "/guardian-devices/session" && method === "GET");
  if (!who) return json({ error: "unauthorized" }, 401);
  if (who.kind === "parent" && who.sessionExpired) return json({ error: "session_expired" }, 401);

  if (who.kind === "parent" && path.startsWith("/guardian-devices")) {
    return guardianDevices(path, method, req, env, who);
  }
  if (path === "/profile/account" && method === "DELETE") {
    if (who.kind !== "parent" || who.installationActive === false) throw new HttpError(403, "guardian_required");
    if (who.familyId && !await hub(env, who.familyId).removeEmptyGuardian(who.id as never)) {
      throw new HttpError(409, "managed_children_remain");
    }
    const cleanup: D1PreparedStatement[] = [];
    if (who.familyId) {
      cleanup.push(env.DB.prepare("DELETE FROM parent_index WHERE parent_id=? AND family_id=?").bind(who.id, who.familyId));
    }
    cleanup.push(
      env.DB.prepare("DELETE FROM guardian_installations WHERE parent_id=?").bind(who.id),
      env.DB.prepare("DELETE FROM guardian_link_receipts WHERE parent_id=?").bind(who.id),
      env.DB.prepare("DELETE FROM guardian_device_accounts WHERE parent_id=?").bind(who.id),
      env.DB.prepare("DELETE FROM pairings WHERE claimed_parent_id=? AND NOT EXISTS " +
        "(SELECT 1 FROM parent_index WHERE parent_id=?)").bind(who.id, who.id),
      env.DB.prepare("DELETE FROM parents WHERE parent_id=? AND NOT EXISTS " +
        "(SELECT 1 FROM parent_index WHERE parent_id=?)").bind(who.id, who.id),
    );
    const results = await env.DB.batch(cleanup);
    if (results.at(-1)?.meta.changes !== 1) throw new HttpError(409, "managed_children_remain");
    return json({ ok: true });
  }

  if (who.kind === "parent" && who.familyId) {
    const family = hub(env, who.familyId);
    const keyApproved = await family.guardianKeyApproved(who.id as never, who.signPub as never, who.encPub as never);
    if (!keyApproved) {
      if (method === "GET" && path === "/family") {
        return json({ familyId: who.familyId, recoveryDevices: await family.recoveryDevices(who.id as never) });
      }
      if (method === "POST" && ["/guardian-invites/recover", "/guardian-invites/claim", "/guardian-invites/finish"].includes(path)) {
        return guardianInvites(path, method, req, env, who, true);
      }
      throw new HttpError(403, "guardian_recovery_required");
    }
  }
  if (who.kind === "parent" && who.installationActive === false) {
    if (path === "/guardian-invites/finish" && method === "POST" && who.familyId) {
      return guardianInvites(path, method, req, env, who, true);
    }
    throw new HttpError(409, "device_link_required");
  }

  if (path === "/profile/name" && method === "PUT") {
    if (who.kind !== "parent") throw new HttpError(403, "guardian_required");
    const b = await body<Record<string, unknown> | null>(req);
    const name = displayName(b?.name);
    if (!name || !b || Object.keys(b).length !== 1) throw new HttpError(400, "invalid_name");
    if (who.familyId) {
      if (!await hub(env, who.familyId).renameParent(who.id as never, name as never)) {
        throw new HttpError(403, "guardian_required");
      }
    } else {
      const result = await env.DB.prepare("UPDATE parents SET name = ? WHERE parent_id = ?").bind(name, who.id).run();
      if (!result.meta.changes) throw new HttpError(403, "guardian_required");
    }
    return json({ name });
  }

  if (path === "/families" && method === "POST") {
    if (who.kind !== "parent") throw new HttpError(403, "forbidden");
    if (who.familyId) return json({ familyId: who.familyId });
    const me = await parentRow(env, who.id);
    if (!me) throw new HttpError(401, "unknown_parent");
    const familyId = crypto.randomUUID();
    const inserted = await env.DB.prepare(
      "INSERT INTO parent_index (oidc_sub, parent_id, family_id) SELECT oidc_sub, parent_id, ? FROM parents " +
      "WHERE parent_id=? AND NOT EXISTS (SELECT 1 FROM parent_index WHERE parent_id=?)",
    ).bind(familyId, who.id, who.id).run();
    if (!inserted.meta.changes) {
      const current = await env.DB.prepare("SELECT family_id FROM parent_index WHERE parent_id = ?").bind(who.id)
        .first<{ family_id: string }>();
      if (!current) throw new HttpError(401, "unknown_parent");
      return json({ familyId: current.family_id });
    }
    await (hub(env, familyId) as never as { addMember(m: object): Promise<unknown> }).addMember({
      id: who.id, kind: "parent", name: me.name, signPub: who.signPub ?? me.sign_pub, encPub: who.encPub ?? me.enc_pub, callOrder: 0,
    });
    return json({ familyId });
  }

  // Old invitations are deliberately unusable, including codes issued before deployment.
  if (path === "/families/invite" || path === "/families/join") throw new HttpError(410, "use_child_invite");

  if (path.startsWith("/guardian-invites/")) return guardianInvites(path, method, req, env, who);

  if (path.startsWith("/pairing/")) return pairingClaim(path, method, req, env, who);

  const familyId = requireFamily(who);
  const h = hub(env, familyId) as never as Record<string, (...args: unknown[]) => Promise<unknown>>;
  if (path === "/device-guardian" && method === "DELETE") {
    if (who.kind !== "parent") throw new HttpError(403, "guardian_required");
    const b = await body<{ deviceId: string; version: number; roster: string; signature: string }>(req);
    if (!b?.deviceId || !Number.isSafeInteger(b.version) || typeof b.roster !== "string" || typeof b.signature !== "string") {
      throw new HttpError(400, "invalid_leave");
    }
    const result = await h.leaveDevice(who.id, b.deviceId, b.version, b.roster, b.signature) as {
      ok: boolean; removeParent?: boolean; removeDevice?: boolean; parentName?: string;
    };
    if (!result.ok) throw new HttpError(409, "roster_changed");
    const cleanup = [env.DB.prepare(
      "DELETE FROM pairings WHERE device_id=? AND claimed_family_id=? AND claimed_parent_id=?",
    ).bind(b.deviceId, familyId, who.id)];
    if (result.removeDevice) {
      cleanup.push(
        env.DB.prepare("DELETE FROM pairings WHERE device_id=? AND EXISTS " +
          "(SELECT 1 FROM device_index WHERE device_id=? AND family_id=?)").bind(b.deviceId, b.deviceId, familyId),
        env.DB.prepare("DELETE FROM device_index WHERE device_id=? AND family_id=?").bind(b.deviceId, familyId),
      );
    }
    if (result.removeParent) {
      if (result.parentName) cleanup.push(env.DB.prepare("UPDATE parents SET name=? WHERE parent_id=?").bind(result.parentName, who.id));
      cleanup.push(env.DB.prepare("DELETE FROM parent_index WHERE parent_id=? AND family_id=?").bind(who.id, familyId));
    }
    if (cleanup.length) await env.DB.batch(cleanup);
    return json({ familyId: result.removeParent ? null : familyId });
  }

  if (!await h.hasMember(who.id)) throw new HttpError(who.kind === "device" ? 401 : 409, "membership_ended");
  const requireDevice = async (deviceId: string) => {
    if (who.kind === "device" ? who.id !== deviceId : !await h.canManageDevice(who.id, deviceId)) {
      throw new HttpError(403, "device_forbidden");
    }
  };

  switch (`${method} ${path}`) {
    case "GET /family": {
      const roster = who.kind === "parent" ? await h.guardianFamilyRoster(who.id) as object
        : { members: await h.listMembers(), keyList: await h.getKeyList() };
      return json({
        familyId, ...roster,
        displayNames: await h.displayNamesFor(who.id, who.kind),
        avatars: await h.avatarsFor(who.id, who.kind),
        deviceIds: who.kind === "parent" ? await h.deviceIdsFor(who.id) : undefined,
        guardiansByDevice: who.kind === "parent" ? await h.guardiansByDevice(who.id) : undefined,
        guardianIds: who.kind === "device" ? await h.guardianIdsFor(who.id) : undefined,
        canEnrollDevice: who.kind === "parent" ? await h.canEnrollDevice(who.id) : undefined,
      });
    }
    case "GET /device-guardian": {
      if (who.kind !== "parent") throw new HttpError(403, "guardian_required");
      const plan = await h.previewLeave(who.id, url.searchParams.get("deviceId") ?? "");
      if (!plan) throw new HttpError(403, "device_forbidden");
      return json(plan);
    }
    case "PUT /profile/avatar": {
      if (who.kind !== "parent") throw new HttpError(403, "guardian_required");
      const b = await body<{ profileId?: unknown; digest?: unknown } | null>(req);
      if (typeof b?.profileId !== "string" || typeof b.digest !== "string" || !/^[a-f0-9]{64}$/.test(b.digest)) {
        throw new HttpError(400, "invalid_avatar");
      }
      if (!await h.changeAvatar(who.id, b.profileId, b.digest)) throw new HttpError(403, "profile_forbidden");
      return json({ ok: true });
    }
    case "PUT /device-name": {
      if (who.kind !== "parent") throw new HttpError(403, "guardian_required");
      const b = await body<{ deviceId?: unknown; name?: unknown } | null>(req);
      const name = displayName(b?.name);
      if (!b || typeof b.deviceId !== "string" || !name || Object.keys(b).length !== 2) {
        throw new HttpError(400, "invalid_name");
      }
      if (!await h.renameDevice(who.id, b.deviceId, name)) throw new HttpError(403, "device_forbidden");
      return json({ name });
    }
    case "POST /guardian-messages": {
      if (who.kind !== "parent") throw new HttpError(403, "guardian_required");
      const b = await body<{ deviceId?: unknown; id?: unknown; sealed?: unknown } | null>(req);
      if (!b || typeof b.deviceId !== "string" || typeof b.id !== "string" || !/^[\da-f-]{36}$/.test(b.id) ||
        typeof b.sealed !== "string" || !b.sealed || b.sealed.length > 4_096) {
        throw new HttpError(400, "invalid_message");
      }
      const result = await h.leaveGuardianMessage(who.id, b.deviceId, b.id, b.sealed) as { ok: boolean };
      if (!result.ok) throw new HttpError(403, "device_forbidden");
      return json(result);
    }
    case "GET /guardian-messages":
      if (who.kind !== "device") throw new HttpError(403, "child_required");
      return json({ messages: await h.guardianMessages(who.id) });
    case "POST /guardian-messages/ack": {
      if (who.kind !== "device") throw new HttpError(403, "child_required");
      const b = await body<{ parentId?: unknown; id?: unknown } | null>(req);
      if (!b || typeof b.parentId !== "string" || typeof b.id !== "string") throw new HttpError(400, "invalid_message");
      return json(await h.acknowledgeGuardianMessage(who.id, b.parentId, b.id));
    }
    case "PUT /key-list": {
      if (who.kind !== "parent") throw new HttpError(403, "forbidden");
      const b = await body<{ version: number; body: string; signatures: string }>(req);
      return json(await h.putKeyList(who.id, b.version, b.body, b.signatures));
    }
    case "GET /key-list":
      if (who.kind === "parent") {
        const { keyList } = await h.guardianFamilyRoster(who.id) as { keyList: unknown };
        return json({ keyList });
      }
      return json({ keyList: await h.getKeyList() });
    case "POST /push-token": {
      const b = await body<{ platform: string; token: string }>(req);
      return json(await h.registerPushToken(who.id, b.platform, b.token, who.kind === "parent" ? who.installationId : undefined));
    }
    case "POST /calls": {
      const b = await body<{ to: string; sealedOffer: string }>(req);
      if (who.kind === "parent") await requireDevice(b.to);
      else if (!await h.canManageDevice(b.to, who.id)) throw new HttpError(403, "device_forbidden");
      return json(await h.startCall(who.id, b, who.kind === "parent" ? who.installationId : undefined));
    }
    case "POST /heartbeat": {
      if (who.kind !== "device") throw new HttpError(403, "forbidden");
      return json(await h.heartbeat(who.id, await body(req)));
    }
    case "GET /device-state": {
      const deviceId = url.searchParams.get("deviceId") ?? "";
      await requireDevice(deviceId);
      return json({ state: await h.getDeviceState(deviceId) });
    }
    case "PUT /config": {
      if (who.kind !== "parent") throw new HttpError(403, "forbidden");
      const b = await body<{ deviceId: string; sealedConfig: string; version: number; mirrors?: Record<string, string>; expectedVersion?: number }>(req);
      await requireDevice(b.deviceId);
      return json(await h.putConfig(b.deviceId, b.sealedConfig, b.version, b.mirrors, b.expectedVersion, who.id));
    }
    case "GET /config": {
      const deviceId = who.kind === "device" ? who.id : (url.searchParams.get("deviceId") ?? "");
      await requireDevice(deviceId);
      return json({ config: await h.getConfig(deviceId, who.kind === "parent" ? who.id : undefined), guardianIds: await h.guardianIdsFor(deviceId) });
    }
    case "POST /maintenance": {
      if (who.kind !== "parent") throw new HttpError(403, "forbidden");
      const b = await body<{ deviceId: string; sealedRequest: string }>(req);
      await requireDevice(b.deviceId);
      return json(await h.putMaintenance(b.deviceId, b.sealedRequest, who.id));
    }
    case "GET /maintenance": {
      if (who.kind !== "device") throw new HttpError(403, "forbidden");
      return json({ maintenance: await h.getMaintenance(who.id) });
    }
    case "POST /maintenance/ack": {
      if (who.kind !== "device") throw new HttpError(403, "forbidden");
      const b = await body<{ accepted: boolean; mode: string }>(req);
      return json(await h.ackMaintenance(who.id, b.accepted, b.mode));
    }
    case "POST /locate": {
      if (who.kind !== "parent") throw new HttpError(403, "forbidden");
      const b = await body<{ deviceId: string; signedRequest: string }>(req);
      await requireDevice(b.deviceId);
      return json(await h.startLocate(who.id, b.deviceId, b.signedRequest));
    }
    case "GET /locate/active": {
      if (who.kind !== "device") throw new HttpError(403, "forbidden");
      return json({ locate: await h.getActiveLocate(who.id) });
    }
    case "POST /locations": {
      if (who.kind !== "device") throw new HttpError(403, "forbidden");
      const b = await body<{ kind: string; measuredAt: number; sealedByParent: Record<string, string> }>(req);
      return json(await h.postLocation(who.id, b.kind, b.measuredAt, b.sealedByParent));
    }
    case "GET /locations": {
      if (who.kind !== "parent") throw new HttpError(403, "forbidden");
      const kinds = (url.searchParams.get("kinds") ?? "hourly,screen_on,last,live").split(",");
      const deviceId = url.searchParams.get("deviceId") ?? "";
      await requireDevice(deviceId);
      return json({ locations: await h.listLocations(who.id, deviceId, kinds) });
    }
    case "GET /ice-servers":
      return json({ iceServers: await iceServers(env) });
  }

  const callMatch = path.match(/^\/calls\/([^/]+)(\/end)?$/);
  if (callMatch && method === "GET" && !callMatch[2]) {
    const state = await h.callState(who.id, callMatch[1], who.kind === "parent" ? who.installationId : undefined);
    if (!state) throw new HttpError(404, "call_not_found");
    return json(state);
  }
  if (callMatch && method === "POST" && callMatch[2]) {
    const request = await body<{ reject?: boolean; busy?: boolean }>(req);
    const ended = await h.endCall(who.id, callMatch[1], request?.reject === true,
      who.kind === "parent" ? who.installationId : undefined, { busy: request?.busy === true });
    if (!ended) throw new HttpError(404, "call_not_found");
    return json({ ok: true });
  }
  const fixMatch = path.match(/^\/locate\/([^/]+)\/fix$/);
  if (fixMatch && method === "POST") {
    if (who.kind !== "device") throw new HttpError(403, "forbidden");
    const b = await body<{ sealedByParent: Record<string, string>; measuredAt: number }>(req);
    return json(await h.locateFix(who.id, fixMatch[1], b.sealedByParent, b.measuredAt));
  }
  const endMatch = path.match(/^\/locate\/([^/]+)\/end$/);
  if (endMatch && method === "POST") {
    if (who.kind !== "parent") throw new HttpError(403, "forbidden");
    return json(await h.locateEnd(who.id, endMatch[1]));
  }

  if (path === "/ws") {
    const headers = new Headers(req.headers);
    headers.set("x-member-id", who.id);
    headers.delete("x-guardian-installation");
    if (who.kind === "parent" && who.installationId) headers.set("x-guardian-installation", who.installationId);
    return (hub(env, familyId) as DurableObjectStub).fetch(new Request(req, { headers }));
  }

  return json({ error: "not_found" }, 404);
}

type InviteResult = { ok: boolean; reason?: string; keyList?: unknown };

async function guardianDevices(path: string, method: string, req: Request, env: Env, who: Extract<Who, { kind: "parent" }>) {
  const family = who.familyId ? hub(env, who.familyId) : null;
  const installationId = who.installationId;
  if (path === "/guardian-devices/session" && method === "GET") {
    if (family && who.installationActive &&
        !await family.guardianKeyApproved(who.id as never, who.signPub as never, who.encPub as never)) {
      throw new HttpError(401, "invalid_guardian_keys");
    }
    return json({ installationId, active: who.installationActive ?? true });
  }
  if (!installationId && path === "/guardian-devices/migrate" && method === "POST") {
    const b = await body<InstallationLogin>(req);
    if (!who.signPub || !who.encPub || !b.installationId || typeof b.proof !== "string" ||
        !await verifyGuardianRoster(`guardian-migrate:${b.installationId}`, b.proof, who.signPub) ||
        (family && !await family.guardianKeyApproved(who.id as never, who.signPub as never, who.encPub as never))) {
      throw new HttpError(403, "migration_unavailable");
    }
    const pubs = { signPub: who.signPub, encPub: who.encPub };
    const id = await registerInstallation(env, who.id, { ...b, ...pubs }, true);
    return json({ token: await issueParentJwt(env, who.id, who.sub, pubs, id) });
  }
  if (!installationId) throw new HttpError(409, "device_update_required");
  if (path === "/guardian-devices/link" && method === "POST" && who.installationActive === false) {
    await env.DB.prepare("DELETE FROM guardian_link_receipts WHERE parent_id=? AND expires_at<=?").bind(who.id, Date.now()).run();
    const existing = await env.DB.prepare(
      "SELECT link_code AS code FROM guardian_installations WHERE id=? AND parent_id=? AND active=0 AND link_expires>? " +
      "UNION ALL SELECT code FROM guardian_link_receipts WHERE id=? AND parent_id=? AND expires_at>?",
    ).bind(installationId, who.id, Date.now(), installationId, who.id, Date.now()).first<{ code: string }>();
    if (existing) return json(existing);
    const code = randomToken();
    await env.DB.prepare(
      "UPDATE guardian_installations SET link_code=?,link_expires=?,sealed=NULL WHERE id=? AND parent_id=? AND active=0",
    ).bind(code, Date.now() + LINK_TTL_MS, installationId, who.id).run();
    return json({ code });
  }
  if (path === "/guardian-devices/link" && method === "GET" && who.installationActive === false) {
    const row = await env.DB.prepare(
      "SELECT sealed FROM guardian_installations WHERE id=? AND parent_id=? AND link_expires>? " +
      "UNION ALL SELECT sealed FROM guardian_link_receipts WHERE id=? AND parent_id=? AND expires_at>?",
    ).bind(installationId, who.id, Date.now(), installationId, who.id, Date.now()).first<{ sealed: string | null }>();
    if (!row) throw new HttpError(409, "link_expired");
    return json(row);
  }
  if (path === "/guardian-devices/activate" && method === "POST" && who.installationActive === false) {
    const b = await body<{ code: string; proof: string } & PubKeys>(req);
    const authorized = await env.DB.prepare(
      "SELECT 1 FROM guardian_installations WHERE parent_id=? AND active=1 AND sign_pub=? AND enc_pub=?",
    ).bind(who.id, b.signPub, b.encPub).first();
    if (!authorized || typeof b.code !== "string" || !INVITE_CODE.test(b.code) || typeof b.proof !== "string" ||
        !await verifyGuardianRoster(`guardian-link:${installationId}:${b.code}`, b.proof, b.signPub)) {
      throw new HttpError(403, "invalid_link_proof");
    }
    const now = Date.now();
    await env.DB.batch([
      env.DB.prepare(
        "INSERT OR IGNORE INTO guardian_link_receipts " +
        "SELECT id,parent_id,sign_pub,enc_pub,link_code,sealed,link_expires FROM guardian_installations " +
        "WHERE id=? AND parent_id=? AND active=0 AND sealed IS NOT NULL AND link_code=? AND link_expires>? " +
        "AND EXISTS (SELECT 1 FROM guardian_installations WHERE parent_id=? AND active=1 AND sign_pub=? AND enc_pub=?)",
      ).bind(installationId, who.id, b.code, now, who.id, b.signPub, b.encPub),
      env.DB.prepare(
        "UPDATE guardian_installations SET active=1,sign_pub=?,enc_pub=?,link_code=NULL,link_expires=NULL,sealed=NULL " +
        "WHERE id=? AND parent_id=? AND active=0 AND EXISTS " +
        "(SELECT 1 FROM guardian_link_receipts WHERE id=? AND code=? AND expires_at>?)",
      ).bind(b.signPub, b.encPub, installationId, who.id, installationId, b.code, now),
    ]);
    const activated = await env.DB.prepare(
      "SELECT 1 FROM guardian_installations i JOIN guardian_link_receipts r ON r.id=i.id " +
      "WHERE i.id=? AND i.parent_id=? AND i.active=1 AND i.sign_pub=? AND i.enc_pub=? AND r.code=? AND r.expires_at>?",
    ).bind(installationId, who.id, b.signPub, b.encPub, b.code, now).first();
    if (!activated) throw new HttpError(409, "link_expired");
    const token = await issueParentJwt(env, who.id, who.sub, { signPub: b.signPub, encPub: b.encPub }, installationId);
    return json({ token });
  }
  if (!who.installationActive) throw new HttpError(403, "device_link_required");
  if (family && !await family.guardianKeyApproved(who.id as never, who.signPub as never, who.encPub as never)) {
    throw new HttpError(401, "invalid_guardian_keys");
  }
  if (path === "/guardian-devices/approve" && method === "POST") {
    const b = await body<{ code: string; encPub: string; sealed: string; installationId?: string; signPub?: string; label?: string }>(req);
    if (typeof b.code !== "string" || !INVITE_CODE.test(b.code) || typeof b.encPub !== "string" ||
        typeof b.sealed !== "string" || !b.sealed || b.sealed.length > 100_000) throw new HttpError(400, "invalid_link");
    if (b.installationId) {
      if (!INSTALLATION_ID.test(b.installationId) || typeof b.signPub !== "string" || b.signPub.length !== 88) {
        throw new HttpError(400, "invalid_installation");
      }
      await env.DB.prepare(
        "INSERT INTO guardian_installations (id,parent_id,label,sign_pub,enc_pub,active,created_at,link_code,link_expires,sealed) " +
        "VALUES (?,?,?,?,?,0,?,?,?,?) ON CONFLICT(id) DO UPDATE SET " +
        "link_code=excluded.link_code,link_expires=excluded.link_expires,sealed=excluded.sealed " +
        "WHERE parent_id=excluded.parent_id AND sign_pub=excluded.sign_pub AND enc_pub=excluded.enc_pub " +
        "AND active=0 AND (link_expires IS NULL OR link_expires<excluded.created_at)",
      ).bind(b.installationId, who.id, typeof b.label === "string" && b.label.trim().slice(0, 80) || "Android",
        b.signPub, b.encPub, Date.now(), b.code, Date.now() + LINK_TTL_MS, b.sealed).run();
      const row = await env.DB.prepare(
        "SELECT 1 FROM guardian_installations WHERE id=? AND parent_id=? AND sign_pub=? AND enc_pub=? " +
        "AND active=0 AND link_code=? AND link_expires>?",
      ).bind(b.installationId, who.id, b.signPub, b.encPub, b.code, Date.now()).first();
      if (!row) throw new HttpError(409, "link_unavailable");
      return json({ ok: true });
    }
    const saved = await env.DB.prepare(
      "UPDATE guardian_installations SET sealed=? WHERE parent_id=? AND active=0 AND link_code=? AND enc_pub=? " +
      "AND link_expires>? AND sealed IS NULL",
    ).bind(b.sealed, who.id, b.code, b.encPub, Date.now()).run();
    if (!saved.meta.changes) throw new HttpError(409, "link_unavailable");
    return json({ ok: true });
  }
  if (path === "/guardian-devices" && method === "GET") {
    const rows = await env.DB.prepare("SELECT id,label FROM guardian_installations WHERE parent_id=? AND active=1 ORDER BY created_at,id")
      .bind(who.id).all<{ id: string; label: string }>();
    return json({ devices: rows.results, currentId: installationId });
  }
  const target = path.split("/")[2];
  if (method === "DELETE" && target && INSTALLATION_ID.test(target)) {
    // Count the other active devices in the deletion itself so concurrent requests leave one active device.
    const [, , remaining] = await env.DB.batch([
      env.DB.prepare(
        "DELETE FROM guardian_installations WHERE id=? AND parent_id=? AND (active=0 OR EXISTS (" +
        "SELECT 1 FROM guardian_installations other WHERE other.parent_id=guardian_installations.parent_id " +
        "AND other.active=1 AND other.id<>guardian_installations.id))",
      ).bind(target, who.id),
      env.DB.prepare(
        "DELETE FROM guardian_link_receipts WHERE id=? AND parent_id=? AND NOT EXISTS (" +
        "SELECT 1 FROM guardian_installations WHERE id=? AND parent_id=?)",
      ).bind(target, who.id, target, who.id),
      env.DB.prepare("SELECT 1 FROM guardian_installations WHERE id=? AND parent_id=?").bind(target, who.id),
    ]);
    if (remaining.results.length) throw new HttpError(409, "last_guardian_device");
    if (family) await family.unlinkInstallation(who.id as never, target as never);
    return json({ ok: true });
  }
  throw new HttpError(404, "not_found");
}

function inviteResult(result: InviteResult): Response {
  return json(result, result.ok ? 200 : 409);
}

async function guardianInvites(path: string, method: string, req: Request, env: Env, who: Who, recovering = false): Promise<Response> {
  const action = path.slice("/guardian-invites/".length);
  if (action === "pending" && method === "GET") {
    if (who.kind !== "device") throw new HttpError(403, "child_required");
    return json({ invite: await hub(env, requireFamily(who)).pendingGuardianInvite(who.id as never) });
  }
  if (method !== "POST") throw new HttpError(404, "not_found");

  if (action === "issue" || action === "approve" || action === "cancel") {
    if (who.kind !== "device") throw new HttpError(403, "child_required");
    const h = hub(env, requireFamily(who));
    const b = await body<{ id: string; version: number; roster: string; signature: string; mirrorVersion?: number; mirror?: string }>(req);
    if (action === "cancel") return inviteResult(await h.cancelGuardianInvite(who.id as never, b.id as never));
    if (action === "issue") return inviteResult(await h.issueGuardianInvite(who.id as never, b.id as never));
    return inviteResult(await h.approveGuardianInvite(
      who.id as never, b.id as never, b.version as never, b.roster as never, b.signature as never,
      b.mirrorVersion as never, b.mirror as never,
    ));
  }

  if (who.kind !== "parent") throw new HttpError(403, "guardian_required");
  if (action === "recover") {
    if (!recovering || !who.familyId || !who.signPub || !who.encPub) throw new HttpError(403, "recovery_unavailable");
    const { deviceId } = await body<{ deviceId: string }>(req);
    return inviteResult(await hub(env, who.familyId).requestGuardianRecovery(
      who.id as never, deviceId as never, who.signPub as never, who.encPub as never,
    ));
  }
  if (action === "request") {
    const { deviceId } = await body<{ deviceId: string }>(req);
    return inviteResult(await hub(env, requireFamily(who)).requestGuardianInvite(who.id as never, deviceId as never));
  }
  if (action !== "claim" && action !== "finish") throw new HttpError(404, "not_found");
  const b = await body<{ familyId: string; deviceId: string; code: string; mac?: string; fingerprint?: string }>(req);
  if (!INVITE_CODE.test(b.code) || !b.familyId || !b.deviceId) throw new HttpError(400, "invalid_invite");
  if (recovering && who.familyId !== b.familyId) throw new HttpError(403, "recovery_family_mismatch");
  if (who.familyId && who.familyId !== b.familyId) {
    // Earlier clients created an empty family automatically at first login.
    const existing = await env.DB.prepare(
      "SELECT 1 FROM device_index WHERE family_id = ? UNION ALL SELECT 1 FROM parent_index WHERE family_id = ? AND parent_id != ? LIMIT 1",
    ).bind(who.familyId, who.familyId, who.id).first();
    if (existing) throw new HttpError(409, "already_in_family");
  }
  const me = await parentRow(env, who.id);
  if (!me) throw new HttpError(401, "unknown_parent");
  const h = hub(env, b.familyId);
  if (action === "claim") {
    const roster = await h.listMembers() as { id: string; kind: string; signPub: string; encPub: string }[];
    const device = roster.find((member) => member.id === b.deviceId && member.kind === "device");
    if (!device || await fingerprint(device.signPub, device.encPub) !== b.fingerprint || typeof b.mac !== "string") {
      throw new HttpError(400, "wrong_device");
    }
    const currentName = who.familyId ? await hub(env, who.familyId).parentName(who.id as never) as string | null : null;
    const claim = { id: who.id, kind: "parent", name: currentName ?? me.name, signPub: who.signPub ?? me.sign_pub, encPub: who.encPub ?? me.enc_pub, callOrder: 99, mac: b.mac };
    return inviteResult(await h.claimGuardianInvite(b.code as never, b.deviceId as never, claim as never, recovering as never));
  }
  const result = await h.guardianInviteStatus(b.code as never, b.deviceId as never, who.id as never, who.signPub as never, who.encPub as never) as InviteResult;
  if (!result.ok || !result.keyList) return inviteResult(result);
  await env.DB.batch([
    env.DB.prepare(
      "DELETE FROM parent_index WHERE parent_id = ? AND family_id = ? AND family_id != ? " +
      "AND NOT EXISTS (SELECT 1 FROM device_index WHERE family_id = parent_index.family_id) " +
      "AND NOT EXISTS (SELECT 1 FROM parent_index AS other WHERE other.family_id = parent_index.family_id AND other.parent_id != ?)",
    ).bind(who.id, who.familyId, b.familyId, who.id),
    env.DB.prepare(
      "INSERT INTO parent_index (oidc_sub, parent_id, family_id) SELECT oidc_sub, parent_id, ? FROM parents " +
      "WHERE parent_id=? AND NOT EXISTS (SELECT 1 FROM parent_index WHERE parent_id=?)",
    ).bind(b.familyId, who.id, who.id),
  ]);
  const indexed = await env.DB.prepare("SELECT 1 FROM parent_index WHERE parent_id = ? AND family_id = ?")
    .bind(who.id, b.familyId).first();
  if (!indexed) throw new HttpError(409, "already_in_family");
  if (recovering && who.installationId) {
    await env.DB.batch([
      env.DB.prepare("DELETE FROM guardian_link_receipts WHERE parent_id=?").bind(who.id),
      env.DB.prepare("DELETE FROM guardian_installations WHERE parent_id=? AND id!=?").bind(who.id, who.installationId),
      env.DB.prepare("UPDATE guardian_installations SET active=1,link_code=NULL,link_expires=NULL,sealed=NULL WHERE parent_id=? AND id=?")
        .bind(who.id, who.installationId),
      env.DB.prepare("INSERT OR IGNORE INTO guardian_device_accounts VALUES (?)").bind(who.id),
    ]);
  }
  return json({ ...result, familyId: b.familyId });
}

interface PairingRow {
  code: string; device_id: string; device_name: string;
  device_sign_pub: string; device_enc_pub: string; expires_at: number;
  claimed_family_id: string | null; claimed_parent_id: string | null;
  parent_pubs_json: string | null; device_token_plain: string | null;
}

async function getPairing(env: Env, code: string): Promise<PairingRow | null> {
  return env.DB.prepare("SELECT * FROM pairings WHERE code = ?").bind(code).first<PairingRow>();
}

/**
 * ペアリングの親側 (設計書 6章)。
 * claim: 端末の公開鍵を返す。保護者アプリは QR の指紋と一致するか自前で確かめる。
 * confirm: 指紋が一致した前提で確定する。親の公開鍵には一時コード由来鍵の MAC を
 * クライアント側で付けて送るため、サーバーは鍵をすり替えられない。
 * ここで端末トークンを発行し、ハッシュだけを device_index に保存する。
 */
async function pairingClaim(path: string, method: string, req: Request, env: Env, who: Who): Promise<Response> {
  if (who.kind !== "parent") throw new HttpError(403, "forbidden");
  const familyId = requireFamily(who);
  if (!await hub(env, familyId).canEnrollDevice(who.id as never)) throw new HttpError(403, "enrollment_forbidden");

  if (path === "/pairing/claim" && method === "POST") {
    const b = await body<{ code: string }>(req);
    const row = await getPairing(env, b.code);
    if (!row || row.expires_at < Date.now()) throw new HttpError(404, "pairing_not_found");
    return json({
      deviceId: row.device_id,
      deviceName: row.device_name,
      signPub: row.device_sign_pub,
      encPub: row.device_enc_pub,
      fingerprint: await fingerprint(row.device_sign_pub, row.device_enc_pub),
      alreadyClaimed: !!row.claimed_family_id,
    });
  }

  if (path === "/pairing/confirm" && method === "POST") {
    const b = await body<{ code: string; parentPubsJson: string }>(req);
    const row = await getPairing(env, b.code);
    if (!row || row.expires_at < Date.now()) throw new HttpError(404, "pairing_not_found");
    if (row.claimed_family_id) throw new HttpError(409, "already_claimed");
    const token = randomToken();
    const now = Date.now();
    const results = await env.DB.batch([
      env.DB.prepare(
        "UPDATE pairings SET claimed_family_id = ?, claimed_parent_id = ?, parent_pubs_json = ?, device_token_plain = ? " +
        "WHERE code = ? AND claimed_family_id IS NULL AND expires_at > ? " +
        "AND NOT EXISTS (SELECT 1 FROM device_index WHERE device_id = ?)",
      ).bind(familyId, who.id, b.parentPubsJson, token, b.code, now, row.device_id),
      env.DB.prepare(
        "INSERT INTO device_index (token_hash, device_id, family_id) SELECT ?, device_id, claimed_family_id FROM pairings " +
        "WHERE code = ? AND device_token_plain = ?",
      ).bind(await sha256Hex(token), b.code, token),
    ]);
    if (results[1].meta.changes !== 1) throw new HttpError(409, "already_claimed");
    const admitted = await (hub(env, familyId) as never as { addMember(m: object): Promise<{ ok: boolean }> }).addMember({
      id: row.device_id, kind: "device", enrolledBy: who.id, name: row.device_name,
      signPub: row.device_sign_pub, encPub: row.device_enc_pub, callOrder: 0,
    });
    if (!admitted.ok) {
      await env.DB.batch([
        env.DB.prepare("DELETE FROM device_index WHERE token_hash = ?").bind(await sha256Hex(token)),
        env.DB.prepare("DELETE FROM pairings WHERE code=? AND device_token_plain=?").bind(b.code, token),
      ]);
      throw new HttpError(403, "enrollment_forbidden");
    }
    return json({ ok: true, deviceId: row.device_id, familyId });
  }

  return json({ error: "not_found" }, 404);
}

/**
 * ペアリングの子ども端末側ポーリング。コード+端末IDを知る端末本人だけが
 * 端末トークンと親の公開鍵 (MAC 付き) を1回だけ受け取る。
 */
async function pairingStatus(url: URL, env: Env): Promise<Response> {
  const code = url.searchParams.get("code") ?? "";
  const deviceId = url.searchParams.get("deviceId") ?? "";
  const row = await getPairing(env, code);
  if (!row || row.device_id !== deviceId) return json({ status: "not_found" }, 404);
  if (row.expires_at < Date.now() && !row.claimed_family_id) return json({ status: "expired" });
  if (!row.claimed_family_id || !row.device_token_plain) return json({ status: "waiting" });
  // トークンは1回渡したら平文を消す
  await env.DB.prepare("UPDATE pairings SET device_token_plain = NULL WHERE code = ?").bind(code).run();
  await env.DB.prepare("DELETE FROM pairings WHERE code = ?").bind(code).run();
  return json({
    status: "claimed",
    deviceToken: row.device_token_plain,
    familyId: row.claimed_family_id,
    parentPubsJson: row.parent_pubs_json,
  });
}

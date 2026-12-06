import type { Env, Who } from "./env";
import { json, sha256Hex, fingerprint, randomCode, randomToken } from "./env";
import { authenticate, issueParentJwt, verifyGoogleIdToken } from "./auth";
import { iceServers } from "./ice";

export { FamilyHub } from "./family-hub";

type HubStub = DurableObjectStub & Record<string, (...args: never[]) => Promise<never>>;

function hub(env: Env, familyId: string): HubStub {
  return env.FAMILY_HUB.get(env.FAMILY_HUB.idFromName(familyId), { locationHint: "apac-ne" }) as unknown as HubStub;
}

async function body<T>(req: Request): Promise<T> {
  return (await req.json()) as T;
}

interface PubKeys { signPub: string; encPub: string }

async function upsertParent(env: Env, sub: string, name: string, pubs: PubKeys): Promise<string> {
  const existing = await env.DB.prepare("SELECT parent_id FROM parents WHERE oidc_sub = ?").bind(sub)
    .first<{ parent_id: string }>();
  const parentId = existing?.parent_id ?? crypto.randomUUID();
  await env.DB.prepare(
    "INSERT INTO parents (oidc_sub, parent_id, name, sign_pub, enc_pub) VALUES (?, ?, ?, ?, ?) " +
      "ON CONFLICT(oidc_sub) DO UPDATE SET name=excluded.name, sign_pub=excluded.sign_pub, enc_pub=excluded.enc_pub",
  ).bind(sub, parentId, name, pubs.signPub, pubs.encPub).run();
  return parentId;
}

async function parentRow(env: Env, parentId: string) {
  return env.DB.prepare("SELECT oidc_sub, parent_id, name, sign_pub, enc_pub FROM parents WHERE parent_id = ?")
    .bind(parentId)
    .first<{ oidc_sub: string; parent_id: string; name: string; sign_pub: string; enc_pub: string }>();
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

  // ---------- 認証 (親) ----------
  if (path === "/auth/dev" && method === "POST") {
    if (env.DEV_AUTH !== "1") throw new HttpError(404, "not_found");
    const b = await body<{ name: string } & PubKeys>(req);
    const sub = `dev:${b.name.trim().toLowerCase()}`;
    const parentId = await upsertParent(env, sub, b.name, b);
    const fam = await env.DB.prepare("SELECT family_id FROM parent_index WHERE parent_id = ? LIMIT 1").bind(parentId)
      .first<{ family_id: string }>();
    return json({ token: await issueParentJwt(env, parentId, sub), parentId, familyId: fam?.family_id ?? null });
  }

  if (path === "/auth/google" && method === "POST") {
    const b = await body<{ idToken: string; name?: string } & PubKeys>(req);
    const verified = await verifyGoogleIdToken(env, b.idToken);
    if (!verified) throw new HttpError(401, "invalid_id_token");
    const parentId = await upsertParent(env, verified.sub, b.name ?? verified.name, b);
    const fam = await env.DB.prepare("SELECT family_id FROM parent_index WHERE parent_id = ? LIMIT 1").bind(parentId)
      .first<{ family_id: string }>();
    return json({ token: await issueParentJwt(env, parentId, verified.sub), parentId, familyId: fam?.family_id ?? null });
  }

  // ---------- ペアリング開始 (子ども端末、未認証) ----------
  if (path === "/pairing" && method === "POST") {
    const b = await body<{ deviceId: string; deviceName: string } & PubKeys>(req);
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
  const who = await authenticate(req, env);
  if (!who) return json({ error: "unauthorized" }, 401);

  if (path === "/families" && method === "POST") {
    if (who.kind !== "parent") throw new HttpError(403, "forbidden");
    if (who.familyId) return json({ familyId: who.familyId });
    const me = await parentRow(env, who.id);
    if (!me) throw new HttpError(401, "unknown_parent");
    const familyId = crypto.randomUUID();
    await env.DB.prepare("INSERT INTO parent_index (oidc_sub, parent_id, family_id) VALUES (?, ?, ?)")
      .bind(me.oidc_sub, who.id, familyId).run();
    await (hub(env, familyId) as never as { addMember(m: object): Promise<unknown> }).addMember({
      id: who.id, kind: "parent", name: me.name, signPub: me.sign_pub, encPub: me.enc_pub, callOrder: 0,
    });
    return json({ familyId });
  }

  if (path === "/families/invite" && method === "POST") {
    if (who.kind !== "parent") throw new HttpError(403, "forbidden");
    const familyId = requireFamily(who);
    const code = randomCode(8);
    await env.DB.prepare("INSERT INTO invites (code, family_id, created_by, expires_at) VALUES (?, ?, ?, ?)")
      .bind(code, familyId, who.id, Date.now() + 24 * 3600_000).run();
    return json({ code });
  }

  if (path === "/families/join" && method === "POST") {
    if (who.kind !== "parent") throw new HttpError(403, "forbidden");
    const b = await body<{ code: string }>(req);
    const invite = await env.DB.prepare("SELECT family_id, expires_at FROM invites WHERE code = ?").bind(b.code)
      .first<{ family_id: string; expires_at: number }>();
    if (!invite || invite.expires_at < Date.now()) throw new HttpError(404, "invite_not_found");
    const me = await parentRow(env, who.id);
    if (!me) throw new HttpError(401, "unknown_parent");
    await env.DB.prepare("INSERT OR IGNORE INTO parent_index (oidc_sub, parent_id, family_id) VALUES (?, ?, ?)")
      .bind(me.oidc_sub, who.id, invite.family_id).run();
    await (hub(env, invite.family_id) as never as { addMember(m: object): Promise<unknown> }).addMember({
      id: who.id, kind: "parent", name: me.name, signPub: me.sign_pub, encPub: me.enc_pub, callOrder: 99,
    });
    await env.DB.prepare("DELETE FROM invites WHERE code = ?").bind(b.code).run();
    // 既存の親が署名済み鍵リストを更新するまで、子ども端末はこの親を信頼しない (設計書 6章)。
    return json({ familyId: invite.family_id });
  }

  if (path.startsWith("/pairing/")) return pairingClaim(path, method, req, env, who);

  const familyId = requireFamily(who);
  const h = hub(env, familyId) as never as Record<string, (...args: unknown[]) => Promise<unknown>>;

  switch (`${method} ${path}`) {
    case "GET /family":
      return json({ familyId, members: await h.listMembers(), keyList: await h.getKeyList() });
    case "PUT /key-list": {
      if (who.kind !== "parent") throw new HttpError(403, "forbidden");
      const b = await body<{ version: number; body: string; signatures: string }>(req);
      return json(await h.putKeyList(b.version, b.body, b.signatures));
    }
    case "GET /key-list":
      return json({ keyList: await h.getKeyList() });
    case "POST /push-token": {
      const b = await body<{ platform: string; token: string }>(req);
      return json(await h.registerPushToken(who.id, b.platform, b.token));
    }
    case "POST /calls": {
      const b = await body<{ to: string; sealedOffer: string }>(req);
      return json(await h.startCall(who.id, b));
    }
    case "POST /heartbeat": {
      if (who.kind !== "device") throw new HttpError(403, "forbidden");
      return json(await h.heartbeat(who.id, await body(req)));
    }
    case "GET /device-state":
      return json({ state: await h.getDeviceState(url.searchParams.get("deviceId") ?? "") });
    case "PUT /config": {
      if (who.kind !== "parent") throw new HttpError(403, "forbidden");
      const b = await body<{ deviceId: string; sealedConfig: string; version: number }>(req);
      return json(await h.putConfig(b.deviceId, b.sealedConfig, b.version));
    }
    case "GET /config": {
      const deviceId = who.kind === "device" ? who.id : (url.searchParams.get("deviceId") ?? "");
      return json({ config: await h.getConfig(deviceId) });
    }
    case "POST /maintenance": {
      if (who.kind !== "parent") throw new HttpError(403, "forbidden");
      const b = await body<{ deviceId: string; sealedRequest: string }>(req);
      return json(await h.putMaintenance(b.deviceId, b.sealedRequest));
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
      return json({ locations: await h.listLocations(who.id, url.searchParams.get("deviceId") ?? "", kinds) });
    }
    case "GET /ice-servers":
      return json({ iceServers: await iceServers(env) });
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
    return (hub(env, familyId) as DurableObjectStub).fetch(new Request(req, { headers }));
  }

  return json({ error: "not_found" }, 404);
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
    if (row.claimed_family_id && row.claimed_family_id !== familyId) throw new HttpError(409, "already_claimed");
    const token = randomToken();
    await env.DB.prepare("DELETE FROM device_index WHERE device_id = ?").bind(row.device_id).run();
    await env.DB.prepare("INSERT INTO device_index (token_hash, device_id, family_id) VALUES (?, ?, ?)")
      .bind(await sha256Hex(token), row.device_id, familyId).run();
    await env.DB.prepare(
      "UPDATE pairings SET claimed_family_id = ?, claimed_parent_id = ?, parent_pubs_json = ?, device_token_plain = ? WHERE code = ?",
    ).bind(familyId, who.id, b.parentPubsJson, token, b.code).run();
    await (hub(env, familyId) as never as { addMember(m: object): Promise<unknown> }).addMember({
      id: row.device_id, kind: "device", name: row.device_name,
      signPub: row.device_sign_pub, encPub: row.device_enc_pub, callOrder: 0,
    });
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

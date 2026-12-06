import { DurableObject } from "cloudflare:workers";
import type { Env } from "./env";
import { sendPush, type PushTarget } from "./push";

interface MemberRow {
  [key: string]: SqlStorageValue;
  id: string;
  kind: string;
  name: string;
  call_order: number;
  sign_pub: string;
  enc_pub: string;
}

interface CallRow {
  [key: string]: SqlStorageValue;
  id: string;
  caller: string;
  callee: string;
  state: string;
  created_at: number;
  sealed_offer: string | null;
}

interface LocateSessionRow {
  [key: string]: SqlStorageValue;
  id: string;
  device_id: string;
  requested_by: string;
  signed_request: string;
  lease_until: number;
  hard_until: number;
  state: string;
}

const RING_TIMEOUT_MS = 30_000;
const LEASE_MS = 45_000;
const LOCATE_HARD_MS = 10 * 60_000;
const SILENT_MS = 60 * 60_000;

/**
 * family ごとに1つの Durable Object。family 内データは付属 SQLite に持つ。
 * sealed_offer / sealed_config / sealed 位置はすべて端末間暗号化済みの不透明文字列で、
 * サーバーは読まずに中継・保管するだけ (設計書 6章)。
 */
export class FamilyHub extends DurableObject<Env> {
  private sql: SqlStorage;

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS members (
        id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL,
        call_order INTEGER NOT NULL DEFAULT 0, sign_pub TEXT NOT NULL, enc_pub TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS key_list (version INTEGER PRIMARY KEY, body TEXT NOT NULL, signatures TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS push_tokens (member_id TEXT NOT NULL, platform TEXT NOT NULL, token TEXT NOT NULL,
        PRIMARY KEY (member_id, token));
      CREATE TABLE IF NOT EXISTS device_state (device_id TEXT PRIMARY KEY, battery INTEGER, power_save INTEGER,
        mode TEXT, last_seen INTEGER, silent_notified_at INTEGER);
      CREATE TABLE IF NOT EXISTS device_config (device_id TEXT PRIMARY KEY, sealed_config TEXT NOT NULL, version INTEGER NOT NULL);
      CREATE TABLE IF NOT EXISTS calls (id TEXT PRIMARY KEY, caller TEXT NOT NULL, callee TEXT NOT NULL,
        state TEXT NOT NULL, created_at INTEGER NOT NULL, answered_at INTEGER, ended_at INTEGER, sealed_offer TEXT);
      CREATE TABLE IF NOT EXISTS locations (id INTEGER PRIMARY KEY AUTOINCREMENT, device_id TEXT NOT NULL,
        kind TEXT NOT NULL, measured_at INTEGER NOT NULL, sealed_by_parent TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS locate_sessions (id TEXT PRIMARY KEY, device_id TEXT NOT NULL, requested_by TEXT NOT NULL,
        signed_request TEXT NOT NULL, lease_until INTEGER NOT NULL, hard_until INTEGER NOT NULL, state TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS maintenance (device_id TEXT PRIMARY KEY, sealed_request TEXT NOT NULL, created_at INTEGER NOT NULL);
    `);
  }

  // ---------- members / key list ----------

  async addMember(m: { id: string; kind: string; name: string; signPub: string; encPub: string; callOrder?: number }) {
    this.sql.exec(
      "INSERT INTO members (id, kind, name, call_order, sign_pub, enc_pub) VALUES (?, ?, ?, ?, ?, ?) " +
        "ON CONFLICT(id) DO UPDATE SET name=excluded.name, sign_pub=excluded.sign_pub, enc_pub=excluded.enc_pub",
      m.id, m.kind, m.name, m.callOrder ?? 0, m.signPub, m.encPub,
    );
    return { ok: true };
  }

  async listMembers() {
    const rows = [...this.sql.exec<MemberRow>("SELECT * FROM members ORDER BY kind DESC, call_order ASC")];
    return rows.map((r) => ({
      id: r.id, kind: r.kind, name: r.name, callOrder: r.call_order, signPub: r.sign_pub, encPub: r.enc_pub,
    }));
  }

  async putKeyList(version: number, body: string, signatures: string) {
    const current = [...this.sql.exec<{ version: number }>("SELECT MAX(version) AS version FROM key_list")][0]?.version ?? 0;
    if (version <= current) return { ok: false, reason: "stale_version", current };
    this.sql.exec("INSERT INTO key_list (version, body, signatures) VALUES (?, ?, ?)", version, body, signatures);
    return { ok: true };
  }

  async getKeyList() {
    const row = [...this.sql.exec<{ version: number; body: string; signatures: string }>(
      "SELECT * FROM key_list ORDER BY version DESC LIMIT 1",
    )][0];
    return row ?? null;
  }

  async registerPushToken(memberId: string, platform: string, token: string) {
    this.sql.exec(
      "INSERT INTO push_tokens (member_id, platform, token) VALUES (?, ?, ?) ON CONFLICT(member_id, token) DO UPDATE SET platform=excluded.platform",
      memberId, platform, token,
    );
    return { ok: true };
  }

  private isMember(id: string): boolean {
    return [...this.sql.exec("SELECT 1 FROM members WHERE id = ?", id)].length > 0;
  }

  private pushTokensOf(memberId: string): PushTarget[] {
    return [...this.sql.exec<{ platform: string; token: string }>(
      "SELECT platform, token FROM push_tokens WHERE member_id = ?", memberId,
    )];
  }

  private parentIds(): string[] {
    return [...this.sql.exec<{ id: string }>("SELECT id FROM members WHERE kind = 'parent'")].map((r) => r.id);
  }

  /** WS でつながっているメンバーへ送る。ローカル開発ではこれが FCM の代わりの起床経路になる。 */
  private sendToMember(memberId: string, msg: unknown) {
    const text = JSON.stringify(msg);
    for (const ws of this.ctx.getWebSockets(memberId)) {
      try { ws.send(text); } catch { /* 切断済みは無視 */ }
    }
  }

  private async wake(memberId: string, msg: Record<string, unknown>, pushData: Record<string, string>) {
    this.sendToMember(memberId, msg);
    await sendPush(this.env, this.pushTokensOf(memberId), pushData);
  }

  // ---------- calls ----------

  async startCall(from: string, body: { to: string; sealedOffer: string }) {
    if (!this.isMember(from) || !this.isMember(body.to)) throw new Error("forbidden");
    const callId = crypto.randomUUID();
    const now = Date.now();
    this.sql.exec(
      "INSERT INTO calls (id, caller, callee, state, created_at, sealed_offer) VALUES (?, ?, ?, 'ringing', ?, ?)",
      callId, from, body.to, now, body.sealedOffer,
    );
    await this.wake(body.to,
      { type: "call.offer", callId, from, sealed: body.sealedOffer },
      { type: "incoming_call", callId, from });
    await this.scheduleNextAlarm();
    return { callId };
  }

  private getCall(id: string): CallRow | null {
    return [...this.sql.exec<CallRow>("SELECT * FROM calls WHERE id = ?", id)][0] ?? null;
  }

  private ringingCallsFor(memberId: string): CallRow[] {
    return [...this.sql.exec<CallRow>(
      "SELECT * FROM calls WHERE callee = ? AND state = 'ringing' AND created_at > ?",
      memberId, Date.now() - RING_TIMEOUT_MS,
    )];
  }

  // ---------- heartbeat / config / maintenance ----------

  async heartbeat(deviceId: string, body: {
    battery?: number; powerSave?: boolean; mode?: string;
    lastFixSealedByParent?: Record<string, string>; lastFixMeasuredAt?: number;
  }) {
    const now = Date.now();
    this.sql.exec(
      "INSERT INTO device_state (device_id, battery, power_save, mode, last_seen, silent_notified_at) VALUES (?, ?, ?, ?, ?, NULL) " +
        "ON CONFLICT(device_id) DO UPDATE SET battery=excluded.battery, power_save=excluded.power_save, mode=excluded.mode, last_seen=excluded.last_seen, silent_notified_at=NULL",
      deviceId, body.battery ?? null, body.powerSave ? 1 : 0, body.mode ?? null, now,
    );
    if (body.lastFixSealedByParent && Object.keys(body.lastFixSealedByParent).length > 0) {
      this.saveLocation(deviceId, "last", body.lastFixMeasuredAt ?? now, body.lastFixSealedByParent);
    }
    const state = { deviceId, battery: body.battery ?? null, powerSave: !!body.powerSave, mode: body.mode ?? null, lastSeen: now };
    for (const pid of this.parentIds()) this.sendToMember(pid, { type: "device.state", state });
    await this.scheduleNextAlarm();
    return { ok: true, serverTime: now, pending: this.pendingForDevice(deviceId) };
  }

  private pendingForDevice(deviceId: string) {
    const cfg = [...this.sql.exec<{ version: number }>("SELECT version FROM device_config WHERE device_id = ?", deviceId)][0];
    const maint = [...this.sql.exec("SELECT 1 FROM maintenance WHERE device_id = ?", deviceId)].length > 0;
    const session = this.activeLocateSession(deviceId);
    return { configVersion: cfg?.version ?? 0, maintenance: maint, locateSessionId: session?.id ?? null };
  }

  async getDeviceState(deviceId: string) {
    const row = [...this.sql.exec<{ battery: number | null; power_save: number; mode: string | null; last_seen: number | null }>(
      "SELECT battery, power_save, mode, last_seen FROM device_state WHERE device_id = ?", deviceId,
    )][0];
    if (!row) return null;
    return { deviceId, battery: row.battery, powerSave: !!row.power_save, mode: row.mode, lastSeen: row.last_seen };
  }

  async putConfig(deviceId: string, sealedConfig: string, version: number) {
    const current = [...this.sql.exec<{ version: number }>("SELECT version FROM device_config WHERE device_id = ?", deviceId)][0]?.version ?? 0;
    if (version <= current) return { ok: false, reason: "stale_version", current };
    this.sql.exec(
      "INSERT INTO device_config (device_id, sealed_config, version) VALUES (?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET sealed_config=excluded.sealed_config, version=excluded.version",
      deviceId, sealedConfig, version,
    );
    await this.wake(deviceId, { type: "config.updated", version }, { type: "config_updated" });
    return { ok: true };
  }

  async getConfig(deviceId: string) {
    const row = [...this.sql.exec<{ sealed_config: string; version: number }>(
      "SELECT sealed_config, version FROM device_config WHERE device_id = ?", deviceId,
    )][0];
    return row ? { sealedConfig: row.sealed_config, version: row.version } : null;
  }

  async putMaintenance(deviceId: string, sealedRequest: string) {
    this.sql.exec(
      "INSERT INTO maintenance (device_id, sealed_request, created_at) VALUES (?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET sealed_request=excluded.sealed_request, created_at=excluded.created_at",
      deviceId, sealedRequest, Date.now(),
    );
    await this.wake(deviceId, { type: "maintenance.request" }, { type: "maintenance" });
    return { ok: true };
  }

  async getMaintenance(deviceId: string) {
    const row = [...this.sql.exec<{ sealed_request: string }>(
      "SELECT sealed_request FROM maintenance WHERE device_id = ?", deviceId,
    )][0];
    return row ? { sealedRequest: row.sealed_request } : null;
  }

  async ackMaintenance(deviceId: string, accepted: boolean, mode: string) {
    this.sql.exec("DELETE FROM maintenance WHERE device_id = ?", deviceId);
    for (const pid of this.parentIds()) {
      this.sendToMember(pid, { type: "maintenance.result", deviceId, accepted, mode });
    }
    return { ok: true };
  }

  // ---------- locations / locate sessions (設計書 7章) ----------

  private saveLocation(deviceId: string, kind: string, measuredAt: number, sealedByParent: Record<string, string>) {
    if (kind === "live" || kind === "last") {
      this.sql.exec("DELETE FROM locations WHERE device_id = ? AND kind = ?", deviceId, kind);
    }
    this.sql.exec(
      "INSERT INTO locations (device_id, kind, measured_at, sealed_by_parent) VALUES (?, ?, ?, ?)",
      deviceId, kind, measuredAt, JSON.stringify(sealedByParent),
    );
    // 定時測位は7日分だけ残す
    this.sql.exec("DELETE FROM locations WHERE kind IN ('hourly','screen_on') AND measured_at < ?", Date.now() - 7 * 24 * 3600_000);
  }

  async postLocation(deviceId: string, kind: string, measuredAt: number, sealedByParent: Record<string, string>) {
    this.saveLocation(deviceId, kind, measuredAt, sealedByParent);
    return { ok: true };
  }

  /** 要求した親宛ての暗号文だけを返す。サーバーは中身を読めない。 */
  async listLocations(parentId: string, deviceId: string, kinds: string[]) {
    const placeholders = kinds.map(() => "?").join(",");
    const rows = [...this.sql.exec<{ kind: string; measured_at: number; sealed_by_parent: string }>(
      `SELECT kind, measured_at, sealed_by_parent FROM locations WHERE device_id = ? AND kind IN (${placeholders}) ORDER BY measured_at DESC LIMIT 200`,
      deviceId, ...kinds,
    )];
    return rows
      .map((r) => {
        let sealed: string | undefined;
        try { sealed = (JSON.parse(r.sealed_by_parent) as Record<string, string>)[parentId]; } catch { sealed = undefined; }
        return sealed ? { kind: r.kind, measuredAt: r.measured_at, sealed } : null;
      })
      .filter((x) => x !== null);
  }

  async startLocate(parentId: string, deviceId: string, signedRequest: string) {
    if (!this.isMember(deviceId)) throw new Error("forbidden");
    const now = Date.now();
    const sessionId = crypto.randomUUID();
    this.sql.exec(
      "INSERT INTO locate_sessions (id, device_id, requested_by, signed_request, lease_until, hard_until, state) VALUES (?, ?, ?, ?, ?, ?, 'active')",
      sessionId, deviceId, parentId, signedRequest, now + LEASE_MS, now + LOCATE_HARD_MS,
    );
    await this.wake(deviceId, { type: "locate.request", sessionId }, { type: "locate", sessionId });
    await this.scheduleNextAlarm();
    return { sessionId, leaseSec: LEASE_MS / 1000 };
  }

  private getSession(sessionId: string): LocateSessionRow | null {
    return [...this.sql.exec<LocateSessionRow>("SELECT * FROM locate_sessions WHERE id = ?", sessionId)][0] ?? null;
  }

  private activeLocateSession(deviceId: string): LocateSessionRow | null {
    const row = [...this.sql.exec<LocateSessionRow>(
      "SELECT * FROM locate_sessions WHERE device_id = ? AND state = 'active' ORDER BY hard_until DESC LIMIT 1", deviceId,
    )][0];
    if (!row) return null;
    if (Date.now() > row.hard_until) {
      this.sql.exec("UPDATE locate_sessions SET state = 'ended' WHERE id = ?", row.id);
      return null;
    }
    return row;
  }

  async getActiveLocate(deviceId: string) {
    const s = this.activeLocateSession(deviceId);
    if (!s) return null;
    const now = Date.now();
    return {
      sessionId: s.id, requestedBy: s.requested_by, signedRequest: s.signed_request,
      leaseRemainingSec: Math.max(0, Math.ceil((s.lease_until - now) / 1000)),
    };
  }

  locateKeepalive(parentId: string, sessionId: string) {
    const s = this.getSession(sessionId);
    if (!s || s.requested_by !== parentId || s.state !== "active") return;
    this.sql.exec("UPDATE locate_sessions SET lease_until = ? WHERE id = ?", Math.min(Date.now() + LEASE_MS, s.hard_until), sessionId);
  }

  async locateEnd(parentId: string, sessionId: string) {
    const s = this.getSession(sessionId);
    if (!s || s.requested_by !== parentId) return { ok: false };
    this.sql.exec("UPDATE locate_sessions SET state = 'ended' WHERE id = ?", sessionId);
    return { ok: true };
  }

  async locateFix(deviceId: string, sessionId: string, sealedByParent: Record<string, string>, measuredAt: number) {
    const s = this.getSession(sessionId);
    const now = Date.now();
    if (!s || s.device_id !== deviceId || s.state !== "active" || now > s.lease_until || now > s.hard_until) {
      return { stop: true as const };
    }
    this.saveLocation(deviceId, "live", measuredAt, sealedByParent);
    const sealed = sealedByParent[s.requested_by];
    if (sealed) this.sendToMember(s.requested_by, { type: "locate.fix", sessionId, sealed, measuredAt });
    return { stop: false as const, leaseRemainingSec: Math.ceil((s.lease_until - now) / 1000) };
  }

  private endSessionsRequestedBy(parentId: string | undefined) {
    if (!parentId) return;
    this.sql.exec("UPDATE locate_sessions SET state = 'ended' WHERE requested_by = ? AND state = 'active'", parentId);
  }

  // ---------- WebSocket (通話中の合図 + ローカル開発時の起床経路) ----------

  async fetch(req: Request): Promise<Response> {
    const member = req.headers.get("x-member-id");
    if (!member || !this.isMember(member)) return new Response("forbidden", { status: 403 });
    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    this.ctx.acceptWebSocket(server, [member]); // Hibernation API。タグ = メンバーID
    for (const c of this.ringingCallsFor(member)) {
      server.send(JSON.stringify({ type: "call.offer", callId: c.id, from: c.caller, sealed: c.sealed_offer }));
    }
    // 接続直後に未処理の仕事を知らせる (FCM を取りこぼした場合の保険にもなる)
    const pending = this.pendingForDevice(member);
    if (pending.maintenance) server.send(JSON.stringify({ type: "maintenance.request" }));
    if (pending.locateSessionId) server.send(JSON.stringify({ type: "locate.request", sessionId: pending.locateSessionId }));
    if (pending.configVersion > 0) server.send(JSON.stringify({ type: "config.updated", version: pending.configVersion }));
    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws: WebSocket, raw: string | ArrayBuffer) {
    const from = this.ctx.getTags(ws)[0];
    if (!from || typeof raw !== "string") return;
    let msg: { type?: string; callId?: string; sessionId?: string; sealed?: string };
    try { msg = JSON.parse(raw); } catch { return; }

    if (msg.type === "ping") { try { ws.send(JSON.stringify({ type: "pong" })); } catch { /* ignore */ } return; }
    if (msg.type === "locate.keepalive" && msg.sessionId) { this.locateKeepalive(from, msg.sessionId); return; }
    if (msg.type === "locate.end" && msg.sessionId) { await this.locateEnd(from, msg.sessionId); return; }

    if (!msg.callId) return;
    const call = this.getCall(msg.callId);
    if (!call || ![call.caller, call.callee].includes(from)) return;
    if (msg.type === "call.answer") {
      this.sql.exec("UPDATE calls SET state = 'accepted', answered_at = ?, sealed_offer = NULL WHERE id = ? AND state = 'ringing'", Date.now(), call.id);
    }
    if (msg.type === "call.end" || msg.type === "call.reject") {
      this.sql.exec("UPDATE calls SET state = 'ended', ended_at = ?, sealed_offer = NULL WHERE id = ?", Date.now(), call.id);
    }
    const to = from === call.caller ? call.callee : call.caller;
    this.sendToMember(to, { ...msg, from });
    await this.scheduleNextAlarm();
  }

  async webSocketClose(ws: WebSocket) {
    // 地図を開いていた親の接続が切れたら、その位置共有セッションをすぐ終える (設計書 7章)。
    // ただし同一メンバーの再接続が残っている場合は終えない。
    const member = this.ctx.getTags(ws)[0];
    if (member && this.ctx.getWebSockets(member).length === 0) this.endSessionsRequestedBy(member);
  }

  // ---------- alarm ----------

  private async scheduleNextAlarm() {
    const candidates: number[] = [];
    const ringing = [...this.sql.exec<{ t: number }>("SELECT MIN(created_at) AS t FROM calls WHERE state = 'ringing'")][0]?.t;
    if (ringing) candidates.push(ringing + RING_TIMEOUT_MS);
    const seen = [...this.sql.exec<{ t: number }>("SELECT MIN(last_seen) AS t FROM device_state WHERE last_seen IS NOT NULL")][0]?.t;
    if (seen) candidates.push(seen + SILENT_MS);
    const lease = [...this.sql.exec<{ t: number }>("SELECT MIN(lease_until) AS t FROM locate_sessions WHERE state = 'active'")][0]?.t;
    if (lease) candidates.push(lease);
    if (candidates.length === 0) return;
    await this.ctx.storage.setAlarm(Math.max(Date.now() + 250, Math.min(...candidates)));
  }

  async alarm() {
    const now = Date.now();
    // 30秒応答なし -> missed。発信側は次の親へ自動で掛け直す (端末側の責務)。
    const expired = [...this.sql.exec<CallRow>("SELECT * FROM calls WHERE state = 'ringing' AND created_at < ?", now - RING_TIMEOUT_MS)];
    for (const c of expired) {
      this.sql.exec("UPDATE calls SET state = 'missed', ended_at = ?, sealed_offer = NULL WHERE id = ?", now, c.id);
      this.sendToMember(c.caller, { type: "call.missed", callId: c.id, to: c.callee });
      this.sendToMember(c.callee, { type: "call.missed", callId: c.id, from: c.caller });
      await sendPush(this.env, this.pushTokensOf(c.callee), { type: "missed_call", callId: c.id, from: c.caller });
    }
    // 生存報告が1時間途絶えたら保護者へ通知 (重複通知は1時間に1回まで)
    const silent = [...this.sql.exec<{ device_id: string; last_seen: number }>(
      "SELECT device_id, last_seen FROM device_state WHERE last_seen IS NOT NULL AND last_seen < ? AND (silent_notified_at IS NULL OR silent_notified_at < ?)",
      now - SILENT_MS, now - SILENT_MS,
    )];
    for (const d of silent) {
      this.sql.exec("UPDATE device_state SET silent_notified_at = ? WHERE device_id = ?", now, d.device_id);
      for (const pid of this.parentIds()) {
        this.sendToMember(pid, { type: "device.silent", deviceId: d.device_id, lastSeen: d.last_seen });
        await sendPush(this.env, this.pushTokensOf(pid), { type: "device_silent", deviceId: d.device_id });
      }
    }
    this.sql.exec("UPDATE locate_sessions SET state = 'ended' WHERE state = 'active' AND hard_until < ?", now);
    await this.scheduleNextAlarm();
  }
}

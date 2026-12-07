import { DurableObject } from "cloudflare:workers";
import type { Env } from "./env";
import { randomToken, sha256Hex } from "./env";
import { canUseInvite, INVITE_TTL_MS, rosterIds, rosterMatches, verifyGuardianRoster, type InvitePhase } from "./guardian-invite";
import { isRecentLocation, LOCATION_RETENTION_MS } from "./location-retention";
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

interface InviteRow {
  [key: string]: SqlStorageValue;
  id: string;
  device_id: string;
  requested_by: string;
  phase: InvitePhase;
  expires_at: number;
  code_hash: string | null;
  claim_json: string | null;
  approved_json: string | null;
}

interface GuardianClaim {
  id: string;
  kind: "parent";
  name: string;
  signPub: string;
  encPub: string;
  callOrder: number;
  mac: string;
}

const RING_TIMEOUT_MS = 30_000;
const PREVIEW_FRAME_MAX_LENGTH = 96_000;
const PREVIEW_FRAME_MIN_INTERVAL_MS = 750;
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
  private lastPreviewFrame = new WeakMap<WebSocket, { callId: string; at: number }>();

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS profile_avatars (
        profile_id TEXT PRIMARY KEY, digest TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS members (
        id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL,
        call_order INTEGER NOT NULL DEFAULT 0, sign_pub TEXT NOT NULL, enc_pub TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS key_list (version INTEGER PRIMARY KEY, body TEXT NOT NULL, signatures TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS push_tokens (member_id TEXT NOT NULL, platform TEXT NOT NULL, token TEXT NOT NULL,
        PRIMARY KEY (member_id, token));
      CREATE TABLE IF NOT EXISTS guardian_push_tokens (
        installation_id TEXT PRIMARY KEY, member_id TEXT NOT NULL, platform TEXT NOT NULL, token TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS device_state (device_id TEXT PRIMARY KEY, battery INTEGER, power_save INTEGER,
        mode TEXT, last_seen INTEGER, silent_notified_at INTEGER);
      CREATE TABLE IF NOT EXISTS device_ringer_state (device_id TEXT PRIMARY KEY, ringer_mode TEXT NOT NULL,
        applied_config_version INTEGER NOT NULL);
      CREATE TABLE IF NOT EXISTS device_school_lock_state (device_id TEXT PRIMARY KEY, school_locked INTEGER NOT NULL,
        school_lock_config_version INTEGER NOT NULL);
      CREATE TABLE IF NOT EXISTS device_config (device_id TEXT PRIMARY KEY, sealed_config TEXT NOT NULL, version INTEGER NOT NULL);
      CREATE TABLE IF NOT EXISTS calls (id TEXT PRIMARY KEY, caller TEXT NOT NULL, callee TEXT NOT NULL,
        state TEXT NOT NULL, created_at INTEGER NOT NULL, answered_at INTEGER, ended_at INTEGER, sealed_offer TEXT);
      CREATE TABLE IF NOT EXISTS call_routing (
        call_id TEXT PRIMARY KEY, caller_installation TEXT, callee_installation TEXT, parallel INTEGER NOT NULL);
      CREATE TABLE IF NOT EXISTS call_dismissals (
        call_id TEXT NOT NULL, installation_id TEXT NOT NULL, PRIMARY KEY(call_id,installation_id));
      CREATE TABLE IF NOT EXISTS locations (id INTEGER PRIMARY KEY AUTOINCREMENT, device_id TEXT NOT NULL,
        kind TEXT NOT NULL, measured_at INTEGER NOT NULL, sealed_by_parent TEXT NOT NULL);
      CREATE INDEX IF NOT EXISTS locations_measured_at ON locations(measured_at);
      CREATE TABLE IF NOT EXISTS locate_sessions (id TEXT PRIMARY KEY, device_id TEXT NOT NULL, requested_by TEXT NOT NULL,
        signed_request TEXT NOT NULL, lease_until INTEGER NOT NULL, hard_until INTEGER NOT NULL, state TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS restricted_guardians (parent_id TEXT PRIMARY KEY);
      CREATE TABLE IF NOT EXISTS schema_migrations (name TEXT PRIMARY KEY);
      CREATE TABLE IF NOT EXISTS guardian_access (parent_id TEXT NOT NULL, device_id TEXT NOT NULL, PRIMARY KEY(parent_id, device_id));
      CREATE TABLE IF NOT EXISTS guardian_messages (device_id TEXT NOT NULL, parent_id TEXT NOT NULL,
        id TEXT NOT NULL, sealed TEXT NOT NULL, PRIMARY KEY(device_id, parent_id));
      CREATE TABLE IF NOT EXISTS guardian_invites (
        id TEXT PRIMARY KEY, device_id TEXT NOT NULL, requested_by TEXT NOT NULL,
        phase TEXT NOT NULL, expires_at INTEGER NOT NULL, code_hash TEXT UNIQUE,
        claim_json TEXT, approved_json TEXT);
      CREATE TABLE IF NOT EXISTS device_command_authors (
        device_id TEXT NOT NULL, command TEXT NOT NULL, parent_id TEXT NOT NULL, PRIMARY KEY(device_id, command));
      CREATE TABLE IF NOT EXISTS guardian_recoveries (
        invite_id TEXT PRIMARY KEY, old_sign_pub TEXT NOT NULL, sign_pub TEXT NOT NULL, enc_pub TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS guardian_key_rotations (parent_id TEXT PRIMARY KEY);
      CREATE TABLE IF NOT EXISTS config_mirrors (device_id TEXT PRIMARY KEY, sealed_by_parent TEXT NOT NULL);
      CREATE TABLE IF NOT EXISTS maintenance (device_id TEXT PRIMARY KEY, sealed_request TEXT NOT NULL, created_at INTEGER NOT NULL);
    `);
    this.ctx.storage.transactionSync(() => {
      if ([...this.sql.exec("SELECT 1 FROM schema_migrations WHERE name='explicit-guardian-access'")].length) return;
      this.sql.exec("INSERT OR IGNORE INTO guardian_access (parent_id, device_id) " +
        "SELECT parent.id, child.id FROM members parent CROSS JOIN members child " +
        "WHERE parent.kind='parent' AND child.kind='device' AND parent.id NOT IN (SELECT parent_id FROM restricted_guardians)");
      this.sql.exec("INSERT INTO schema_migrations VALUES ('explicit-guardian-access')");
    });
    this.pruneLocations();
  }

  // ---------- members / key list ----------

  async addMember(m: { id: string; kind: string; name: string; signPub: string; encPub: string; callOrder?: number; enrolledBy?: string }) {
    if (m.kind === "device" && (!m.enrolledBy || !this.isMember(m.enrolledBy) || this.isRestrictedGuardian(m.enrolledBy))) {
      return { ok: false };
    }
    this.sql.exec(
      "INSERT INTO members (id, kind, name, call_order, sign_pub, enc_pub) VALUES (?, ?, ?, ?, ?, ?) " +
        "ON CONFLICT(id) DO UPDATE SET name=excluded.name, sign_pub=excluded.sign_pub, enc_pub=excluded.enc_pub",
      m.id, m.kind, m.name, m.callOrder ?? 0, m.signPub, m.encPub,
    );
    if (m.kind === "device") {
      this.sql.exec("INSERT OR IGNORE INTO guardian_access VALUES (?, ?)", m.enrolledBy!, m.id);
    }
    return { ok: true };
  }

  async listMembers() {
    return this.rosterMembers();
  }

  private rosterMembers() {
    const rows = [...this.sql.exec<MemberRow>("SELECT * FROM members ORDER BY kind DESC, call_order ASC")];
    return rows.map((r) => ({
      id: r.id, kind: r.kind, name: r.name, callOrder: r.call_order, signPub: r.sign_pub, encPub: r.enc_pub,
    }));
  }

  async putKeyList(actorId: string, version: number, body: string, signatures: string) {
    if (this.isRestrictedGuardian(actorId)) return { ok: false, reason: "forbidden" };
    const signer = this.rosterMembers().find((member) => member.id === actorId && member.kind === "parent");
    let signature: string | undefined;
    try {
      const entries = JSON.parse(signatures) as { by: string; sig: string }[];
      signature = entries.find((entry) => entry.by === actorId)?.sig;
    } catch { /* invalid signature list */ }
    if (!signer || !signature || !await verifyGuardianRoster(body, signature, signer.signPub)) {
      return { ok: false, reason: "invalid_signature" };
    }
    return this.ctx.storage.transactionSync(() => {
      const latest = this.latestKeyList();
      const current = latest?.version ?? 0;
      if (version !== current + 1) return { ok: false, reason: "stale_version", current };
      if (!rosterMatches(body, version, this.rosterMembers(), [actorId, ...rosterIds(latest?.body)])) {
        return { ok: false, reason: "unknown_member" };
      }
      this.sql.exec("INSERT INTO key_list (version, body, signatures) VALUES (?, ?, ?)", version, body, signatures);
      return { ok: true };
    });
  }

  async getKeyList() {
    return this.latestKeyList();
  }

  async guardianFamilyRoster(parentId: string) {
    const members = this.rosterMembers();
    const managed = new Set(this.sql.exec<{ device_id: string }>(
      "SELECT device_id FROM guardian_access WHERE parent_id=?", parentId,
    ).toArray().map(({ device_id }) => device_id));
    const visible = members.filter((member) => member.kind !== "device" || managed.has(member.id));
    const latest = this.latestKeyList();
    // The signature covers the full body, so an out-of-scope row cannot be stripped from it.
    const visibleIds = new Set(visible.map(({ id }) => id));
    const keyListRestricted = visible.length !== members.length ||
      rosterIds(latest?.body).some((id) => !visibleIds.has(id));
    return {
      members: visible,
      keyList: keyListRestricted ? null : latest,
      keyListVersion: latest?.version ?? 0,
      keyListRestricted,
    };
  }

  private latestKeyList() {
    const row = [...this.sql.exec<{ version: number; body: string; signatures: string }>(
      "SELECT * FROM key_list ORDER BY version DESC LIMIT 1",
    )][0];
    return row ?? null;
  }

  async canEnrollDevice(parentId: string): Promise<boolean> {
    return this.isMember(parentId) && !this.isRestrictedGuardian(parentId);
  }

  private isRestrictedGuardian(parentId: string): boolean {
    return [...this.sql.exec("SELECT 1 FROM restricted_guardians WHERE parent_id = ?", parentId)].length > 0;
  }

  private mayManage(parentId: string, deviceId: string): boolean {
    return [...this.sql.exec(
      "SELECT 1 FROM members parent JOIN members child ON child.id = ? AND child.kind = 'device' " +
      "WHERE parent.id = ? AND parent.kind = 'parent' AND " +
      "EXISTS (SELECT 1 FROM guardian_access WHERE parent_id = parent.id AND device_id = child.id)",
      deviceId, parentId,
    )].length > 0;
  }

  async canManageDevice(parentId: string, deviceId: string): Promise<boolean> {
    return this.mayManage(parentId, deviceId);
  }

  async deviceIdsFor(parentId: string): Promise<string[]> {
    return (await this.listMembers()).filter((m) => m.kind === "device" && this.mayManage(parentId, m.id)).map((m) => m.id);
  }

  async guardianIdsFor(deviceId: string): Promise<string[]> {
    return this.parentIds().filter((id) => this.mayManage(id, deviceId));
  }

  async hasMember(id: string) {
    return this.isMember(id);
  }

  async guardiansByDevice(parentId: string) {
    const devices = await this.deviceIdsFor(parentId);
    return Object.fromEntries(await Promise.all(devices.map(async (id) => [id, await this.guardianIdsFor(id)])));
  }

  async removeEmptyGuardian(parentId: string): Promise<boolean> {
    if (this.accessCount("parent_id", parentId) !== 0) return false;
    this.ctx.storage.transactionSync(() => {
      this.sql.exec("DELETE FROM guardian_invites WHERE requested_by=? OR json_extract(claim_json, '$.id')=?",
        parentId, parentId);
      this.sql.exec("DELETE FROM restricted_guardians WHERE parent_id=?", parentId);
      this.pruneRecoveries();
      this.removeMember(parentId);
      if (!this.rosterMembers().length) this.sql.exec("DELETE FROM key_list");
    });
    for (const ws of this.ctx.getWebSockets(parentId)) {
      try { ws.close(1008, "account deleted"); } catch { /* already disconnected */ }
    }
    return true;
  }

  private leavePlan(parentId: string, deviceId: string) {
    const removeParent = this.isMember(parentId) && this.accessCount("parent_id", parentId) === 1;
    const removeDevice = this.isMember(deviceId) && this.accessCount("device_id", deviceId) === 1;
    const removed = new Set([...(removeParent ? [parentId] : []), ...(removeDevice ? [deviceId] : [])]);
    const latest = this.latestKeyList();
    return {
      removeParent, removeDevice, version: (latest?.version ?? 0) + 1,
      roster: this.rosterMembers().filter((m) => !removed.has(m.id) && rosterIds(latest?.body).includes(m.id)),
    };
  }

  private accessCount(column: "parent_id" | "device_id", id: string) {
    return this.sql.exec<{ count: number }>(`SELECT COUNT(*) AS count FROM guardian_access WHERE ${column} = ?`, id).one().count;
  }

  async previewLeave(parentId: string, deviceId: string) {
    if (!this.mayManage(parentId, deviceId)) return null;
    const { version, roster } = this.leavePlan(parentId, deviceId);
    return { version, memberIds: roster.map((m) => m.id) };
  }

  async leaveDevice(parentId: string, deviceId: string, version: number, body: string, signature: string) {
    if (!this.mayManage(parentId, deviceId)) {
      return { ok: true, removeParent: !this.isMember(parentId), removeDevice: !this.isMember(deviceId) };
    }
    const parent = this.rosterMembers().find((member) => member.id === parentId);
    if (!parent || !await verifyGuardianRoster(body, signature, parent.signPub)) return { ok: false };
    const plan = this.leavePlan(parentId, deviceId);
    if (!this.mayManage(parentId, deviceId) || version !== plan.version ||
        !rosterMatches(body, version, plan.roster, plan.roster.map((m) => m.id))) return { ok: false };

    // Capture routing information before deleting any push registrations.
    const deviceTokens = plan.removeDevice ? this.pushTokensOf(deviceId) : [];
    const parentTokens = plan.removeParent ? this.pushTokensOf(parentId) : [];
    const calls = [...this.sql.exec<{ id: string }>(
      "SELECT id FROM calls WHERE (caller=? AND callee=?) OR (caller=? AND callee=?)", parentId, deviceId, deviceId, parentId,
    )];
    this.ctx.storage.transactionSync(() => {
      this.sql.exec("DELETE FROM guardian_access WHERE parent_id=? AND device_id=?", parentId, deviceId);
      this.sql.exec("DELETE FROM guardian_messages WHERE parent_id=? AND device_id=?", parentId, deviceId);
      this.sql.exec("DELETE FROM guardian_invites WHERE device_id=? AND (requested_by=? OR json_extract(claim_json, '$.id')=?)",
        deviceId, parentId, parentId);
      this.sql.exec("DELETE FROM locate_sessions WHERE requested_by=? AND device_id=?", parentId, deviceId);
      this.sql.exec("DELETE FROM calls WHERE (caller=? AND callee=?) OR (caller=? AND callee=?)", parentId, deviceId, deviceId, parentId);
      const maintenanceAuthor = this.commandAuthor(deviceId, "maintenance");
      if (!maintenanceAuthor || maintenanceAuthor === parentId) {
        this.sql.exec("DELETE FROM maintenance WHERE device_id=?", deviceId);
        this.sql.exec("DELETE FROM device_command_authors WHERE device_id=? AND command='maintenance'", deviceId);
      }
      if (plan.removeDevice) {
        for (const table of ["device_state", "device_ringer_state", "device_school_lock_state", "device_config", "config_mirrors", "locations", "locate_sessions", "guardian_messages", "guardian_invites", "maintenance", "device_command_authors"]) {
          this.sql.exec(`DELETE FROM ${table} WHERE device_id=?`, deviceId);
        }
        this.sql.exec("DELETE FROM calls WHERE caller=? OR callee=?", deviceId, deviceId);
        this.removeMember(deviceId);
      } else {
        this.removeLocationAndConfigCopies(deviceId, parentId);
        const configAuthor = this.commandAuthor(deviceId, "config");
        if (!configAuthor || configAuthor === parentId) {
          this.sql.exec("UPDATE device_config SET sealed_config='' WHERE device_id=?", deviceId);
          this.sql.exec("DELETE FROM config_mirrors WHERE device_id=?", deviceId);
          this.sql.exec("DELETE FROM device_command_authors WHERE device_id=? AND command='config'", deviceId);
        }
      }
      if (plan.removeParent) {
        this.sql.exec("DELETE FROM restricted_guardians WHERE parent_id=?", parentId);
        this.sql.exec("DELETE FROM guardian_invites WHERE requested_by=? OR json_extract(claim_json, '$.id')=?", parentId, parentId);
        this.removeMember(parentId);
      }
      const signatures = JSON.stringify([{ by: parentId, sig: signature }]);
      this.sql.exec("DELETE FROM key_list");
      this.sql.exec("INSERT INTO key_list VALUES (?, ?, ?)", version, body, signatures);
      this.sql.exec("UPDATE guardian_invites SET approved_json=? WHERE phase='approved'",
        JSON.stringify({ version, body, signatures }));
      this.pruneRecoveries();
    });
    for (const call of calls) {
      this.sendToMember(parentId, { type: "call.end", callId: call.id, from: deviceId });
      this.sendToMember(deviceId, { type: "call.end", callId: call.id, from: parentId });
    }
    this.notifyNameChange(this.rosterMembers().map((m) => m.id));
    for (const [id, tokens] of [[deviceId, deviceTokens], [parentId, parentTokens]] as const) {
      if (this.isMember(id)) continue;
      this.sendToMember(id, { type: "members.updated" });
      this.ctx.waitUntil(sendPush(this.env, tokens, { type: "members_updated" }));
      for (const ws of this.ctx.getWebSockets(id)) {
        try { ws.close(1008, "membership ended"); } catch { /* already disconnected */ }
      }
    }
    await this.scheduleNextAlarm();
    return { ok: true, removeParent: plan.removeParent, removeDevice: plan.removeDevice, parentName: parent.name };
  }

  private removeMember(id: string) {
    this.sql.exec("DELETE FROM members WHERE id=?", id);
    this.sql.exec("DELETE FROM push_tokens WHERE member_id=?", id);
    this.sql.exec("DELETE FROM guardian_push_tokens WHERE member_id=?", id);
    this.sql.exec("DELETE FROM guardian_key_rotations WHERE parent_id=?", id);
    this.sql.exec("DELETE FROM profile_avatars WHERE profile_id=?", id);
  }

  private removeLocationAndConfigCopies(deviceId: string, parentId: string) {
    for (const row of this.sql.exec<{ id: number; sealed_by_parent: string }>(
      "SELECT id, sealed_by_parent FROM locations WHERE device_id=?", deviceId,
    ).toArray()) {
      const copies = JSON.parse(row.sealed_by_parent) as Record<string, string>;
      delete copies[parentId];
      if (Object.keys(copies).length) this.sql.exec("UPDATE locations SET sealed_by_parent=? WHERE id=?", JSON.stringify(copies), row.id);
      else this.sql.exec("DELETE FROM locations WHERE id=?", row.id);
    }
    const config = this.sql.exec<{ sealed_by_parent: string }>("SELECT sealed_by_parent FROM config_mirrors WHERE device_id=?", deviceId).toArray()[0];
    if (config) {
      const copies = JSON.parse(config.sealed_by_parent) as Record<string, string>;
      delete copies[parentId];
      this.saveConfigMirrors(deviceId, copies);
    }
  }

  async leaveGuardianMessage(parentId: string, deviceId: string, id: string, sealed: string) {
    if (!this.mayManage(parentId, deviceId)) return { ok: false };
    this.sql.exec(
      "INSERT INTO guardian_messages (device_id, parent_id, id, sealed) VALUES (?, ?, ?, ?) " +
        "ON CONFLICT(device_id, parent_id) DO UPDATE SET id=excluded.id, sealed=excluded.sealed",
      deviceId, parentId, id, sealed,
    );
    this.ctx.waitUntil(this.wake(deviceId, { type: "guardian.message" }, { type: "guardian_message" }));
    return { ok: true };
  }

  async guardianMessages(deviceId: string) {
    return [...this.sql.exec<{ id: string; parent_id: string; sealed: string }>(
      "SELECT id, parent_id, sealed FROM guardian_messages WHERE device_id = ?", deviceId,
    )].map((row) => ({ id: row.id, parentId: row.parent_id, sealed: row.sealed }));
  }

  async acknowledgeGuardianMessage(deviceId: string, parentId: string, id: string) {
    this.sql.exec("DELETE FROM guardian_messages WHERE device_id = ? AND parent_id = ? AND id = ?", deviceId, parentId, id);
    return { ok: true };
  }

  private async visibleProfiles(memberId: string, kind: "parent" | "device") {
    const deviceIds = kind === "device" ? [memberId] : await this.deviceIdsFor(memberId);
    const visible = new Set([memberId, ...deviceIds]);
    for (const deviceId of deviceIds) {
      for (const guardianId of await this.guardianIdsFor(deviceId)) visible.add(guardianId);
    }
    return visible;
  }

  async displayNamesFor(memberId: string, kind: "parent" | "device") {
    const visible = await this.visibleProfiles(memberId, kind);
    return Object.fromEntries(this.rosterMembers()
      .filter((member) => visible.has(member.id))
      .map((member) => [member.id, member.name]));
  }

  async avatarsFor(memberId: string, kind: "parent" | "device") {
    const visible = await this.visibleProfiles(memberId, kind);
    return Object.fromEntries([...this.sql.exec<{ profile_id: string; digest: string }>(
      "SELECT profile_id, digest FROM profile_avatars",
    )].filter((row) => visible.has(row.profile_id)).map((row) => [row.profile_id, row.digest]));
  }

  async changeAvatar(parentId: string, profileId: string, digest: string) {
    const kind = parentId === profileId ? "parent" : "device";
    if (kind === "parent" ? await this.parentName(parentId) === null : !this.mayManage(parentId, profileId)) return false;
    if (this.avatarDigest(profileId) === digest) return true;
    this.sql.exec("INSERT INTO profile_avatars (profile_id, digest) VALUES (?, ?) " +
      "ON CONFLICT(profile_id) DO UPDATE SET digest=excluded.digest", profileId, digest);
    this.notifyNameChange([...await this.visibleProfiles(profileId, kind)]);
    return true;
  }

  private avatarDigest(profileId: string): string | undefined {
    return [...this.sql.exec<{ digest: string }>("SELECT digest FROM profile_avatars WHERE profile_id = ?", profileId)][0]?.digest;
  }

  private async relayAvatar(from: string, message: Record<string, unknown>) {
    const { type, profileId, digest, to, sealed } = message;
    if (typeof profileId !== "string" || typeof digest !== "string" || this.avatarDigest(profileId) !== digest) return;
    const profile = this.rosterMembers().find((member) => member.id === profileId);
    if (profile?.kind !== "parent" && profile?.kind !== "device") return;
    const audience = await this.visibleProfiles(profileId, profile.kind);
    if (!audience.has(from)) return;
    if (type === "avatar.request") {
      for (const id of audience) {
        if (id !== from) this.sendToMember(id, { type, profileId, digest, from });
      }
    } else if (typeof to === "string" && to !== from && audience.has(to) &&
               typeof sealed === "string" && sealed.length > 0 && sealed.length <= 65_536) {
      this.sendToMember(to, { type, profileId, digest, from, sealed });
    }
  }

  async renameParent(parentId: string, name: string): Promise<boolean> {
    if (await this.parentName(parentId) === null) return false;
    this.sql.exec("UPDATE members SET name = ? WHERE kind = 'parent' AND id = ?", name, parentId);
    const recipients = new Set([parentId]);
    for (const deviceId of await this.deviceIdsFor(parentId)) {
      recipients.add(deviceId);
      for (const guardianId of await this.guardianIdsFor(deviceId)) recipients.add(guardianId);
    }
    this.notifyNameChange([...recipients]);
    return true;
  }

  async parentName(parentId: string): Promise<string | null> {
    return [...this.sql.exec<{ name: string }>("SELECT name FROM members WHERE id = ? AND kind = 'parent'", parentId)][0]?.name ?? null;
  }

  async renameDevice(parentId: string, deviceId: string, name: string): Promise<boolean> {
    if (!this.mayManage(parentId, deviceId)) return false;
    this.sql.exec("UPDATE members SET name = ? WHERE kind = 'device' AND id = ?", name, deviceId);
    this.notifyNameChange([deviceId, ...await this.guardianIdsFor(deviceId)]);
    return true;
  }

  private notifyNameChange(recipients: string[]) {
    this.ctx.waitUntil(Promise.allSettled(recipients.map((id) =>
      this.wake(id, { type: "members.updated" }, { type: "members_updated" }))));
  }

  private inviteById(id: string): InviteRow | undefined {
    return [...this.sql.exec<InviteRow>("SELECT * FROM guardian_invites WHERE id = ?", id)][0];
  }

  private async inviteByCode(code: string): Promise<InviteRow | undefined> {
    const hash = await sha256Hex(code);
    return [...this.sql.exec<InviteRow>("SELECT * FROM guardian_invites WHERE code_hash = ?", hash)][0];
  }

  async guardianKeyApproved(parentId: string, signPub?: string, encPub?: string) {
    const member = this.rosterMembers().find((entry) => entry.id === parentId && entry.kind === "parent");
    if (!member) return true;
    if (signPub && encPub) return member.signPub === signPub && member.encPub === encPub;
    return !this.sql.exec("SELECT parent_id FROM guardian_key_rotations WHERE parent_id=?", parentId).toArray().length;
  }

  async recoveryDevices(parentId: string) {
    return this.rosterMembers().filter((entry) => entry.kind === "device" && this.mayManage(parentId, entry.id))
      .map(({ id, name }) => ({ id, name }));
  }

  private recoveryFor(inviteId: string) {
    return this.sql.exec<{ old_sign_pub: string; sign_pub: string; enc_pub: string }>(
      "SELECT old_sign_pub, sign_pub, enc_pub FROM guardian_recoveries WHERE invite_id=?", inviteId,
    ).toArray()[0];
  }

  private pruneRecoveries() {
    this.sql.exec("DELETE FROM guardian_recoveries WHERE invite_id NOT IN (SELECT id FROM guardian_invites)");
  }

  async requestGuardianRecovery(parentId: string, deviceId: string, signPub: string, encPub: string) {
    const guardian = this.rosterMembers().find((member) => member.id === parentId && member.kind === "parent");
    if (!guardian || !this.mayManage(parentId, deviceId) || (guardian.signPub === signPub || guardian.encPub === encPub)) return { ok: false };
    const now = Date.now();
    const id = crypto.randomUUID();
    const result = this.ctx.storage.transactionSync(() => {
      this.sql.exec("DELETE FROM guardian_invites WHERE expires_at <= ?", now);
      this.pruneRecoveries();
      const pending = this.sql.exec<InviteRow>(
        "SELECT * FROM guardian_invites WHERE device_id=? AND phase!='approved'", deviceId,
      ).toArray()[0];
      if (pending) {
        const same = this.recoveryFor(pending.id);
        return pending.requested_by === parentId && same?.sign_pub === signPub && same.enc_pub === encPub;
      }
      this.sql.exec("INSERT INTO guardian_invites (id, device_id, requested_by, phase, expires_at) VALUES (?, ?, ?, 'requested', ?)",
        id, deviceId, parentId, now + INVITE_TTL_MS);
      this.sql.exec("INSERT INTO guardian_recoveries VALUES (?, ?, ?, ?)", id, guardian.signPub, signPub, encPub);
      return true;
    });
    if (result) await this.wake(deviceId, { type: "guardian.invite" }, { type: "guardian_invite" });
    return { ok: result };
  }

  async requestGuardianInvite(parentId: string, deviceId: string) {
    if (!this.mayManage(parentId, deviceId)) return { ok: false };
    const now = Date.now();
    const id = crypto.randomUUID();
    this.ctx.storage.transactionSync(() => {
      this.sql.exec("DELETE FROM guardian_invites WHERE expires_at <= ?", now);
      this.pruneRecoveries();
      if ([...this.sql.exec("SELECT 1 FROM guardian_invites WHERE device_id = ? AND phase != 'approved'", deviceId)].length) return;
      this.sql.exec(
        "INSERT INTO guardian_invites (id, device_id, requested_by, phase, expires_at) VALUES (?, ?, ?, 'requested', ?)",
        id, deviceId, parentId, now + INVITE_TTL_MS,
      );
    });
    await this.wake(deviceId, { type: "guardian.invite" }, { type: "guardian_invite" });
    return { ok: true };
  }

  async pendingGuardianInvite(deviceId: string) {
    const row = [...this.sql.exec<InviteRow>(
      "SELECT * FROM guardian_invites WHERE device_id = ? AND phase != 'approved' AND expires_at > ? ORDER BY expires_at DESC LIMIT 1",
      deviceId, Date.now(),
    )][0];
    if (!row) return null;
    const requester = [...this.sql.exec<MemberRow>("SELECT * FROM members WHERE id = ?", row.requested_by)][0];
    return {
      id: row.id, phase: row.phase, requestedBy: row.requested_by, requesterName: requester?.name,
      expiresAt: row.expires_at, isRecovery: this.recoveryFor(row.id) !== undefined, claim: row.claim_json ? JSON.parse(row.claim_json) as GuardianClaim : null,
    };
  }

  async cancelGuardianInvite(deviceId: string, id: string) {
    this.sql.exec("DELETE FROM guardian_invites WHERE id = ? AND device_id = ? AND phase != 'approved'", id, deviceId);
    this.pruneRecoveries();
    return { ok: true };
  }

  async issueGuardianInvite(deviceId: string, id: string) {
    const code = randomToken();
    const hash = await sha256Hex(code);
    const expiresAt = Date.now() + INVITE_TTL_MS;
    const row = this.inviteById(id);
    if (!row || row.device_id !== deviceId || !canUseInvite(row.phase, "requested", row.expires_at, Date.now())) {
      return { ok: false };
    }
    this.sql.exec("UPDATE guardian_invites SET phase = 'issued', code_hash = ?, expires_at = ? WHERE id = ?", hash, expiresAt, id);
    return { ok: true, code, expiresAt };
  }

  async claimGuardianInvite(code: string, deviceId: string, claimant: GuardianClaim, recovering = false) {
    const row = await this.inviteByCode(code);
    if (!row || row.device_id !== deviceId || row.expires_at <= Date.now()) return { ok: false };
    const device = (await this.listMembers()).find((m) => m.id === deviceId && m.kind === "device");
    if (!device) return { ok: false };
    const current = this.inviteById(row.id);
    if (!current || current.expires_at <= Date.now()) return { ok: false };
    const recovery = this.recoveryFor(current.id);
    if (recovery) {
      if (current.requested_by !== claimant.id || recovery.sign_pub !== claimant.signPub || recovery.enc_pub !== claimant.encPub ||
          !this.mayManage(claimant.id, deviceId)) return { ok: false };
    } else if (recovering) return { ok: false };
    if (!canUseInvite(current.phase, "issued", current.expires_at, Date.now())) {
      const existing = current.claim_json ? JSON.parse(current.claim_json) as GuardianClaim : null;
      if (existing?.id !== claimant.id || existing.signPub !== claimant.signPub || existing.encPub !== claimant.encPub) {
        return { ok: false };
      }
      return { ok: true, device };
    }
    if (!recovery && this.mayManage(claimant.id, deviceId)) return { ok: false };
    this.sql.exec("UPDATE guardian_invites SET phase = 'claimed', claim_json = ? WHERE id = ?", JSON.stringify(claimant), row.id);
    this.sendToMember(deviceId, { type: "guardian.invite" });
    return { ok: true, device };
  }

  async approveGuardianInvite(
    deviceId: string, id: string, version: number, body: string, signature: string,
    mirrorVersion?: number, mirror?: string,
  ) {
    const signer = this.rosterMembers().find((member) => member.id === deviceId && member.kind === "device");
    if (!signer || !await verifyGuardianRoster(body, signature, signer.signPub)) {
      return { ok: false, reason: "invalid_signature" };
    }
    const pending = this.inviteById(id);
    if (!pending?.claim_json) return { ok: false, reason: "invalid_invite" };
    const claimantId = (JSON.parse(pending.claim_json) as GuardianClaim).id;
    if (!await this.env.DB.prepare("SELECT 1 FROM parents WHERE parent_id=?").bind(claimantId).first()) {
      this.sql.exec("DELETE FROM guardian_invites WHERE id=? AND phase!='approved'", id);
      this.pruneRecoveries();
      return { ok: false, reason: "account_deleted" };
    }
    const result = this.ctx.storage.transactionSync(() => {
      const row = this.inviteById(id);
      if (!row || row.device_id !== deviceId || !row.claim_json ||
          !canUseInvite(row.phase, "claimed", row.expires_at, Date.now())) return { ok: false, reason: "invalid_invite" };
      const claimant = JSON.parse(row.claim_json) as GuardianClaim;
      if (claimant.id !== claimantId) return { ok: false, reason: "invalid_invite" };
      const members = [...this.sql.exec<MemberRow>("SELECT * FROM members")].map((r) => ({
        id: r.id, kind: r.kind, name: r.name, signPub: r.sign_pub, encPub: r.enc_pub,
      }));
      const latest = this.latestKeyList();
      const current = latest?.version ?? 0;
      if (version !== current + 1) return { ok: false, reason: "stale_key_list" };
      const existing = members.find((member) => member.id === claimant.id);
      const recovery = this.recoveryFor(id);
      if (recovery) {
        if (row.requested_by !== claimant.id || !this.mayManage(claimant.id, deviceId) ||
            existing?.signPub !== recovery.old_sign_pub || recovery.sign_pub !== claimant.signPub ||
            recovery.enc_pub !== claimant.encPub) return { ok: false, reason: "invalid_recovery" };
      } else if (existing && (existing.kind !== "parent" || existing.signPub !== claimant.signPub || existing.encPub !== claimant.encPub)) {
        return { ok: false, reason: "invalid_claimant" };
      }
      const allowed = recovery ? members.map((member) => member.id === claimant.id ? claimant : member)
        : existing ? members : [...members, claimant];
      if (!rosterMatches(body, version, allowed, [deviceId, claimant.id, ...rosterIds(latest?.body)])) {
        return { ok: false, reason: "invalid_roster" };
      }
      const signatures = JSON.stringify([{ by: deviceId, sig: signature }]);
      if (recovery) {
        this.sql.exec("UPDATE members SET sign_pub=?, enc_pub=? WHERE id=?", claimant.signPub, claimant.encPub, claimant.id);
        this.sql.exec("INSERT OR IGNORE INTO guardian_key_rotations VALUES (?)", claimant.id);
        this.sql.exec("DELETE FROM push_tokens WHERE member_id=?", claimant.id);
        this.sql.exec("DELETE FROM guardian_push_tokens WHERE member_id=?", claimant.id);
        for (const child of members.filter((member) => member.kind === "device" && this.mayManage(claimant.id, member.id))) {
          this.removeLocationAndConfigCopies(child.id, claimant.id);
        }
        this.sql.exec("DELETE FROM locate_sessions WHERE requested_by=?", claimant.id);
        const ringing = this.sql.exec<{ id: string; caller: string; callee: string }>(
          "SELECT id, caller, callee FROM calls WHERE (caller=? OR callee=?) AND state IN ('ringing','accepted')",
          claimant.id, claimant.id,
        ).toArray();
        this.sql.exec("DELETE FROM calls WHERE caller=? OR callee=?", claimant.id, claimant.id);
        for (const call of ringing) {
          const peer = call.caller === claimant.id ? call.callee : call.caller;
          this.sendToMember(peer, { type: "call.end", callId: call.id, from: claimant.id });
        }
        for (const ws of this.ctx.getWebSockets(claimant.id)) {
          try { ws.close(1008, "guardian keys changed"); } catch { /* already disconnected */ }
        }
      } else if (!existing) {
        this.sql.exec("INSERT INTO members (id, kind, name, call_order, sign_pub, enc_pub) VALUES (?, 'parent', ?, ?, ?, ?)",
          claimant.id, claimant.name, claimant.callOrder, claimant.signPub, claimant.encPub);
        this.sql.exec("INSERT INTO restricted_guardians (parent_id) VALUES (?)", claimant.id);
      }
      this.sql.exec("INSERT OR IGNORE INTO guardian_access (parent_id, device_id) VALUES (?, ?)", claimant.id, deviceId);
      const activeConfig = [...this.sql.exec<{ version: number }>("SELECT version FROM device_config WHERE device_id = ?", deviceId)][0];
      if (typeof mirror === "string" && activeConfig && activeConfig.version === mirrorVersion) {
        const saved = [...this.sql.exec<{ sealed_by_parent: string }>(
          "SELECT sealed_by_parent FROM config_mirrors WHERE device_id = ?", deviceId,
        )][0];
        const mirrors = saved ? JSON.parse(saved.sealed_by_parent) as Record<string, string> : {};
        mirrors[claimant.id] = mirror;
        this.saveConfigMirrors(deviceId, mirrors);
      }
      this.sql.exec("INSERT INTO key_list (version, body, signatures) VALUES (?, ?, ?)", version, body, signatures);
      this.sql.exec(
        "UPDATE guardian_invites SET phase = 'approved', approved_json = ? WHERE id = ?",
        JSON.stringify({ version, body, signatures }), id,
      );
      return { ok: true, version, body, signatures };
    });
    if (result.ok) {
      const members = await this.listMembers();
      await Promise.allSettled(members.filter((member) => member.id !== deviceId)
        .map((member) => this.wake(member.id, { type: "members.updated" }, { type: "members_updated" })));
    }
    return result;
  }

  async guardianInviteStatus(code: string, deviceId: string, parentId: string, signPub?: string, encPub?: string) {
    const row = await this.inviteByCode(code);
    if (!row || row.device_id !== deviceId || row.expires_at <= Date.now() || !row.claim_json) return { ok: false };
    const claimant = JSON.parse(row.claim_json) as GuardianClaim;
    if (claimant.id !== parentId || ((signPub || this.recoveryFor(row.id)) &&
        (claimant.signPub !== signPub || claimant.encPub !== encPub))) return { ok: false };
    return { ok: true, keyList: row.approved_json ? JSON.parse(row.approved_json) as object : null };
  }

  async registerPushToken(memberId: string, platform: string, token: string, installationId?: string) {
    if (installationId) {
      if (!await this.activeInstallation(memberId, installationId)) return { ok: false };
      this.sql.exec("DELETE FROM push_tokens WHERE member_id=? AND token=?", memberId, token);
      this.sql.exec("DELETE FROM guardian_push_tokens WHERE token=? AND installation_id!=?", token, installationId);
      this.sql.exec(
        "INSERT INTO guardian_push_tokens VALUES (?,?,?,?) ON CONFLICT(installation_id) DO UPDATE " +
        "SET member_id=excluded.member_id,platform=excluded.platform,token=excluded.token",
        installationId, memberId, platform, token,
      );
      return { ok: true };
    }
    this.sql.exec(
      "INSERT INTO push_tokens (member_id, platform, token) VALUES (?, ?, ?) ON CONFLICT(member_id, token) DO UPDATE SET platform=excluded.platform",
      memberId, platform, token,
    );
    return { ok: true };
  }

  async unlinkInstallation(memberId: string, installationId: string) {
    const tokens = this.sql.exec<{ platform: string; token: string }>(
      "SELECT platform,token FROM guardian_push_tokens WHERE member_id=? AND installation_id=?",
      memberId, installationId,
    ).toArray();
    this.sql.exec("DELETE FROM guardian_push_tokens WHERE member_id=? AND installation_id=?", memberId, installationId);
    const calls = this.sql.exec<{ id: string }>(
      "SELECT c.id FROM calls c JOIN call_routing r ON r.call_id=c.id " +
      "WHERE (c.caller=? AND r.caller_installation=?) OR (c.callee=? AND r.callee_installation=?)",
      memberId, installationId, memberId, installationId,
    ).toArray();
    for (const { id } of calls) await this.endCall(memberId, id, false, installationId, { unlinked: true });
    this.sql.exec("DELETE FROM call_routing WHERE caller_installation=? OR callee_installation=?", installationId, installationId);
    this.sql.exec("DELETE FROM call_dismissals WHERE installation_id=?", installationId);
    for (const ws of this.ctx.getWebSockets(installationId)) {
      if (this.ctx.getTags(ws)[0] !== memberId) continue;
      try {
        ws.send(JSON.stringify({ type: "guardian.device_unlinked" }));
        ws.close(1008, "device unlinked");
      } catch { /* already disconnected */ }
    }
    this.ctx.waitUntil(sendPush(this.env, tokens, { type: "guardian_device_unlinked" }));
  }

  private async activeInstallation(memberId: string, installationId: string) {
    return !!await this.env.DB.prepare("SELECT 1 FROM guardian_installations WHERE id=? AND parent_id=? AND active=1")
      .bind(installationId, memberId).first();
  }

  private isMember(id: string): boolean {
    return [...this.sql.exec("SELECT 1 FROM members WHERE id = ?", id)].length > 0;
  }

  private pushTokensOf(memberId: string): PushTarget[] {
    return [...this.sql.exec<{ platform: string; token: string }>(
      "SELECT platform,token FROM push_tokens WHERE member_id=? UNION " +
      "SELECT platform,token FROM guardian_push_tokens WHERE member_id=?", memberId, memberId,
    )];
  }

  private parentIds(): string[] {
    return [...this.sql.exec<{ id: string }>("SELECT id FROM members WHERE kind = 'parent'")].map((r) => r.id);
  }

  /** WS でつながっているメンバーへ送る。ローカル開発ではこれが FCM の代わりの起床経路になる。 */
  private sendToMember(memberId: string, msg: unknown, only?: string | null, except?: string | null) {
    const text = JSON.stringify(msg);
    for (const ws of this.ctx.getWebSockets(memberId)) {
      const installation = this.ctx.getTags(ws)[1];
      if ((only && installation !== only) || (except && installation === except)) continue;
      try { ws.send(text); } catch { /* 切断済みは無視 */ }
    }
  }

  private async wake(memberId: string, msg: Record<string, unknown>, pushData: Record<string, string>, only?: string | null) {
    this.sendToMember(memberId, msg, only);
    await sendPush(this.env, this.pushTokensOf(memberId), pushData);
  }

  // ---------- calls ----------

  async startCall(from: string, body: { to: string; sealedOffer: string }, installationId?: string) {
    if (!this.mayManage(from, body.to) && !this.mayManage(body.to, from)) throw new Error("forbidden");
    const targets = await this.env.DB.prepare("SELECT id FROM guardian_installations WHERE parent_id=? AND active=1")
      .bind(body.to).all<{ id: string }>();
    const only = targets.results.length === 1 ? targets.results[0].id : null;
    const parallel = targets.results.length > 1;
    const callId = crypto.randomUUID();
    const now = Date.now();
    this.sql.exec(
      "INSERT INTO calls (id, caller, callee, state, created_at, sealed_offer) VALUES (?, ?, ?, 'ringing', ?, ?)",
      callId, from, body.to, now, body.sealedOffer,
    );
    this.sql.exec("INSERT INTO call_routing VALUES (?,?,?,?)", callId, installationId ?? null, only, parallel ? 1 : 0);
    await this.wake(body.to,
      { type: "call.offer", callId, from, sealed: body.sealedOffer, parallel },
      { type: "incoming_call", callId, callerId: from }, only);
    await this.scheduleNextAlarm();
    return { callId, parallel };
  }

  private getCall(id: string): CallRow | null {
    return [...this.sql.exec<CallRow>("SELECT * FROM calls WHERE id = ?", id)][0] ?? null;
  }

  private callRouting(id: string) {
    return this.sql.exec<{ caller_installation: string | null; callee_installation: string | null; parallel: number }>(
      "SELECT caller_installation,callee_installation,parallel FROM call_routing WHERE call_id=?", id,
    ).toArray()[0];
  }

  private dismissed(id: string, installationId?: string): boolean {
    return !!installationId && this.sql.exec(
      "SELECT 1 FROM call_dismissals WHERE call_id=? AND installation_id=?", id, installationId,
    ).toArray().length > 0;
  }

  private relayPreviewFrame(ws: WebSocket, call: CallRow, sealed: string) {
    const now = Date.now();
    const last = this.lastPreviewFrame.get(ws);
    if (last?.callId === call.id && now - last.at < PREVIEW_FRAME_MIN_INTERVAL_MS) return;
    this.lastPreviewFrame.set(ws, { callId: call.id, at: now });
    const text = JSON.stringify({ type: "call.preview-frame", callId: call.id, from: call.caller, sealed });
    for (const recipient of this.ctx.getWebSockets(call.callee)) {
      const installation = this.ctx.getTags(recipient)[1];
      if (!installation || this.dismissed(call.id, installation)) continue;
      try { recipient.send(text); } catch { /* 切断済みは無視 */ }
    }
  }

  private callBelongsTo(call: CallRow, member: string, installationId?: string): boolean {
    const routing = this.callRouting(call.id);
    const expected = member === call.caller ? routing?.caller_installation : routing?.callee_installation;
    return (!expected || installationId === expected) && !this.dismissed(call.id, installationId);
  }

  async callState(member: string, id: string, installationId?: string) {
    const call = this.getCall(id);
    if (!call || (call.caller !== member && call.callee !== member)) return null;
    if (!this.callBelongsTo(call, member, installationId)) return { state: "ended" };
    const expired = call.state === "ringing" && Date.now() >= call.created_at + RING_TIMEOUT_MS;
    return { state: expired ? "ended" : call.state };
  }

  async endCall(member: string, id: string, reject: boolean, installationId?: string,
    options: { unlinked?: boolean; busy?: boolean } = {}) {
    const call = this.getCall(id);
    if (!call || (call.caller !== member && call.callee !== member)) return false;
    if (!this.callBelongsTo(call, member, installationId)) return true;
    if (call.state !== "ringing" && call.state !== "accepted") return true;
    const declined = reject && member === call.callee;
    if (declined && call.state === "accepted") return true;
    const routing = this.callRouting(id);
    if (!options.unlinked && call.state === "ringing" && routing?.parallel && member === call.callee && installationId &&
        (!declined || options.busy)) {
      this.sql.exec("INSERT OR IGNORE INTO call_dismissals VALUES (?,?)", id, installationId);
      return true;
    }
    this.sql.exec("UPDATE calls SET state = 'ended', ended_at = ?, sealed_offer = NULL WHERE id = ?", Date.now(), id);
    const to = member === call.caller ? call.callee : call.caller;
    this.sendToMember(to, { type: declined ? "call.reject" : "call.end", callId: id, from: member });
    if (declined && routing?.parallel && installationId) {
      this.notifyOtherInstallations(call.callee, installationId, id, "call.end");
    } else if (member === call.caller && routing?.parallel) {
      this.ctx.waitUntil(sendPush(this.env, this.pushTokensOf(to), { type: "call_state_changed", callId: id }));
    }
    await this.scheduleNextAlarm();
    return true;
  }

  private notifyOtherInstallations(memberId: string, installationId: string, callId: string,
    type: "call.answered_elsewhere" | "call.end") {
    this.sendToMember(memberId, { type, callId }, null, installationId);
    const others = this.sql.exec<{ platform: string; token: string }>(
      "SELECT platform,token FROM guardian_push_tokens WHERE member_id=? AND installation_id!=?",
      memberId, installationId,
    ).toArray();
    this.ctx.waitUntil(sendPush(this.env, others, { type: "call_state_changed", callId }));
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
    ringerMode?: string; schoolLocked?: boolean; appliedConfigVersion?: number;
    lastFixSealedByParent?: Record<string, string>; lastFixMeasuredAt?: number;
  }) {
    if (!this.isMember(deviceId)) return { ok: false };
    const now = Date.now();
    this.sql.exec(
      "INSERT INTO device_state (device_id, battery, power_save, mode, last_seen, silent_notified_at) VALUES (?, ?, ?, ?, ?, NULL) " +
        "ON CONFLICT(device_id) DO UPDATE SET battery=excluded.battery, power_save=excluded.power_save, mode=excluded.mode, last_seen=excluded.last_seen, silent_notified_at=NULL",
      deviceId, body.battery ?? null, body.powerSave ? 1 : 0, body.mode ?? null, now,
    );
    if (body.lastFixMeasuredAt !== undefined && body.lastFixSealedByParent && Object.keys(body.lastFixSealedByParent).length > 0) {
      this.saveLocation(deviceId, "last", body.lastFixMeasuredAt, body.lastFixSealedByParent);
    }
    const configVersion = body.appliedConfigVersion;
    if (typeof configVersion === "number" && Number.isSafeInteger(configVersion) && configVersion >= 0) {
      if (body.ringerMode === "normal" || body.ringerMode === "vibrate" || body.ringerMode === "silent") {
        this.sql.exec(
          "INSERT INTO device_ringer_state (device_id, ringer_mode, applied_config_version) VALUES (?, ?, ?) " +
            "ON CONFLICT(device_id) DO UPDATE SET ringer_mode=excluded.ringer_mode, applied_config_version=excluded.applied_config_version " +
            "WHERE excluded.applied_config_version >= device_ringer_state.applied_config_version",
          deviceId, body.ringerMode, configVersion,
        );
      }
      if (typeof body.schoolLocked === "boolean") {
        this.sql.exec(
          "INSERT INTO device_school_lock_state (device_id, school_locked, school_lock_config_version) VALUES (?, ?, ?) " +
            "ON CONFLICT(device_id) DO UPDATE SET school_locked=excluded.school_locked, school_lock_config_version=excluded.school_lock_config_version " +
            "WHERE excluded.school_lock_config_version >= device_school_lock_state.school_lock_config_version",
          deviceId, body.schoolLocked ? 1 : 0, configVersion,
        );
      }
    }
    const state = await this.getDeviceState(deviceId);
    for (const pid of await this.guardianIdsFor(deviceId)) this.sendToMember(pid, { type: "device.state", state });
    await this.scheduleNextAlarm();
    return {
      ok: true, serverTime: now, pending: this.pendingForDevice(deviceId),
      avatars: await this.avatarsFor(deviceId, "device"), guardianIds: await this.guardianIdsFor(deviceId),
      keyListVersion: this.latestKeyList()?.version ?? 0,
    };
  }

  private pendingForDevice(deviceId: string) {
    const cfg = [...this.sql.exec<{ version: number }>("SELECT version FROM device_config WHERE device_id = ?", deviceId)][0];
    const maint = [...this.sql.exec("SELECT 1 FROM maintenance WHERE device_id = ?", deviceId)].length > 0;
    const session = this.activeLocateSession(deviceId);
    return { configVersion: cfg?.version ?? 0, maintenance: maint, locateSessionId: session?.id ?? null };
  }

  async getDeviceState(deviceId: string) {
    const row = [...this.sql.exec<{
      battery: number | null; power_save: number; mode: string | null; last_seen: number | null;
      ringer_mode: string | null; applied_config_version: number | null;
      school_locked: number | null; school_lock_config_version: number | null;
    }>(
      "SELECT battery, power_save, mode, last_seen, ringer_mode, applied_config_version, school_locked, school_lock_config_version FROM device_state " +
        "LEFT JOIN device_ringer_state USING(device_id) LEFT JOIN device_school_lock_state USING(device_id) " +
        "WHERE device_state.device_id = ?", deviceId,
    )][0];
    if (!row) return null;
    return { deviceId, battery: row.battery, powerSave: !!row.power_save, mode: row.mode, lastSeen: row.last_seen,
      ringerMode: row.ringer_mode, appliedConfigVersion: row.applied_config_version,
      schoolLocked: row.school_locked === null ? null : row.school_locked === 1,
      schoolLockConfigVersion: row.school_lock_config_version };
  }

  private commandAuthor(deviceId: string, command: string): string | undefined {
    return this.sql.exec<{ parent_id: string }>(
      "SELECT parent_id FROM device_command_authors WHERE device_id=? AND command=?", deviceId, command,
    ).toArray()[0]?.parent_id;
  }

  private setCommandAuthor(deviceId: string, command: string, parentId: string) {
    this.sql.exec("INSERT INTO device_command_authors VALUES (?, ?, ?) " +
      "ON CONFLICT(device_id, command) DO UPDATE SET parent_id=excluded.parent_id", deviceId, command, parentId);
  }

  async putConfig(deviceId: string, sealedConfig: string, version: number, mirrors: Record<string, string> | undefined, expectedVersion: number | undefined, parentId: string) {
    if (!this.mayManage(parentId, deviceId)) return { ok: false, reason: "forbidden" };
    const current = [...this.sql.exec<{ version: number }>("SELECT version FROM device_config WHERE device_id = ?", deviceId)][0]?.version ?? 0;
    if (version <= current || (expectedVersion !== undefined && expectedVersion !== current)) {
      return { ok: false, reason: "stale_version", current };
    }
    this.sql.exec(
      "INSERT INTO device_config (device_id, sealed_config, version) VALUES (?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET sealed_config=excluded.sealed_config, version=excluded.version",
      deviceId, sealedConfig, version,
    );
    this.setCommandAuthor(deviceId, "config", parentId);
    this.saveConfigMirrors(deviceId, Object.fromEntries(Object.entries(mirrors ?? {}).filter(([id]) => this.mayManage(id, deviceId))));
    await this.wake(deviceId, { type: "config.updated", version }, { type: "config_updated" });
    return { ok: true };
  }

  private saveConfigMirrors(deviceId: string, mirrors: Record<string, string>) {
    this.sql.exec("INSERT INTO config_mirrors (device_id, sealed_by_parent) VALUES (?, ?) ON CONFLICT(device_id) DO UPDATE SET sealed_by_parent=excluded.sealed_by_parent",
      deviceId, JSON.stringify(mirrors));
  }

  async getConfig(deviceId: string, parentId?: string) {
    const row = [...this.sql.exec<{ sealed_config: string; version: number }>(
      "SELECT sealed_config, version FROM device_config WHERE device_id = ?", deviceId,
    )][0];
    if (!row) return null;
    const mirror = [...this.sql.exec<{ sealed_by_parent: string }>(
      "SELECT sealed_by_parent FROM config_mirrors WHERE device_id = ?", deviceId,
    )][0];
    const sealedForParent = parentId && mirror ? (JSON.parse(mirror.sealed_by_parent) as Record<string, string>)[parentId] : undefined;
    return { sealedConfig: row.sealed_config, version: row.version, sealedForParent };
  }

  async putMaintenance(deviceId: string, sealedRequest: string, parentId: string) {
    if (!this.mayManage(parentId, deviceId)) return { ok: false };
    this.setCommandAuthor(deviceId, "maintenance", parentId);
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
    this.sql.exec("DELETE FROM device_command_authors WHERE device_id=? AND command='maintenance'", deviceId);
    for (const pid of await this.guardianIdsFor(deviceId)) {
      this.sendToMember(pid, { type: "maintenance.result", deviceId, accepted, mode });
    }
    return { ok: true };
  }

  // ---------- locations / locate sessions (設計書 7章) ----------

  private pruneLocations(now = Date.now()) {
    this.sql.exec("DELETE FROM locations WHERE measured_at <= ? OR measured_at > ?", now - LOCATION_RETENTION_MS, now + 60_000);
  }

  private saveLocation(deviceId: string, kind: string, measuredAt: number, sealedByParent: Record<string, string>): boolean {
    const now = Date.now();
    this.pruneLocations(now);
    if (!isRecentLocation(measuredAt, now)) return false;
    const copies = Object.fromEntries(Object.entries(sealedByParent).filter(([id]) => this.mayManage(id, deviceId)));
    if (!Object.keys(copies).length) return false;
    if (kind === "live" || kind === "last") {
      if ([...this.sql.exec("SELECT 1 FROM locations WHERE device_id = ? AND kind = ? AND measured_at > ?", deviceId, kind, measuredAt)].length) {
        return false;
      }
      this.sql.exec("DELETE FROM locations WHERE device_id = ? AND kind = ?", deviceId, kind);
    }
    this.sql.exec(
      "INSERT INTO locations (device_id, kind, measured_at, sealed_by_parent) VALUES (?, ?, ?, ?)",
      deviceId, kind, measuredAt, JSON.stringify(copies),
    );
    return true;
  }

  async postLocation(deviceId: string, kind: string, measuredAt: number, sealedByParent: Record<string, string>) {
    const saved = this.saveLocation(deviceId, kind, measuredAt, sealedByParent);
    await this.scheduleNextAlarm();
    return { ok: true, saved };
  }

  /** 要求した親宛ての暗号文だけを返す。サーバーは中身を読めない。 */
  async listLocations(parentId: string, deviceId: string, kinds: string[]) {
    this.pruneLocations();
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
    if (!this.mayManage(parentId, deviceId)) throw new Error("forbidden");
    const now = Date.now();
    const sessionId = crypto.randomUUID();
    this.sql.exec("UPDATE locate_sessions SET state = 'ended' WHERE device_id = ? AND state = 'active'", deviceId);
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
    if (Date.now() >= Math.min(row.lease_until, row.hard_until)) {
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
    const now = Date.now();
    if (!s || s.requested_by !== parentId || s.state !== "active" || now >= Math.min(s.lease_until, s.hard_until)) return;
    this.sql.exec("UPDATE locate_sessions SET lease_until = ? WHERE id = ?", Math.min(now + LEASE_MS, s.hard_until), sessionId);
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
    const saved = this.saveLocation(deviceId, "live", measuredAt, sealedByParent);
    const sealed = sealedByParent[s.requested_by];
    if (saved && sealed) this.sendToMember(s.requested_by, { type: "locate.fix", sessionId, sealed, measuredAt });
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
    const installationId = req.headers.get("x-guardian-installation") ?? undefined;
    if (installationId && !await this.activeInstallation(member, installationId)) {
      return new Response("forbidden", { status: 403 });
    }
    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    this.ctx.acceptWebSocket(server, installationId ? [member, installationId] : [member]);
    for (const c of this.ringingCallsFor(member)) {
      if (!this.callBelongsTo(c, member, installationId)) continue;
      server.send(JSON.stringify({ type: "call.offer", callId: c.id, from: c.caller,
        sealed: c.sealed_offer, parallel: !!this.callRouting(c.id)?.parallel }));
    }
    // 接続直後に未処理の仕事を知らせる (FCM を取りこぼした場合の保険にもなる)
    if (await this.pendingGuardianInvite(member)) server.send(JSON.stringify({ type: "guardian.invite" }));
    if ((await this.guardianMessages(member)).length) server.send(JSON.stringify({ type: "guardian.message" }));
    const pending = this.pendingForDevice(member);
    if (pending.maintenance) server.send(JSON.stringify({ type: "maintenance.request" }));
    if (pending.locateSessionId) server.send(JSON.stringify({ type: "locate.request", sessionId: pending.locateSessionId }));
    if (pending.configVersion > 0) server.send(JSON.stringify({ type: "config.updated", version: pending.configVersion }));
    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws: WebSocket, raw: string | ArrayBuffer) {
    const [from, installationId] = this.ctx.getTags(ws);
    if (!from || !this.isMember(from) || typeof raw !== "string") return;
    let msg: { type?: string; callId?: string; sessionId?: string; sealed?: string; busy?: boolean };
    try { msg = JSON.parse(raw); } catch { return; }
    if (!msg || typeof msg !== "object") return;

    if (msg.type === "ping") { try { ws.send(JSON.stringify({ type: "pong" })); } catch { /* ignore */ } return; }
    if (msg.type === "locate.keepalive" && msg.sessionId) { this.locateKeepalive(from, msg.sessionId); return; }
    if (msg.type === "locate.end" && msg.sessionId) { await this.locateEnd(from, msg.sessionId); return; }

    if (msg.type === "avatar.request" || msg.type === "avatar.payload") {
      if (raw.length <= 67_000) await this.relayAvatar(from, msg);
      return;
    }
    if (!msg.callId) return;
    const call = this.getCall(msg.callId);
    if (!call || ![call.caller, call.callee].includes(from)) return;
    if (!this.callBelongsTo(call, from, installationId)) return;
    if (msg.type === "call.end" || msg.type === "call.reject") {
      await this.endCall(from, call.id, msg.type === "call.reject", installationId, { busy: msg.busy === true });
      return;
    }
    if (call.state !== "ringing" && call.state !== "accepted") return;
    if (call.state === "ringing" && Date.now() >= call.created_at + RING_TIMEOUT_MS) return;
    const routing = this.callRouting(call.id);
    if (msg.type === "call.preview-frame") {
      if (routing?.parallel && call.state === "ringing" && from === call.caller &&
          this.mayManage(call.callee, from) &&
          typeof msg.sealed === "string" && msg.sealed.length > 0 && raw.length <= PREVIEW_FRAME_MAX_LENGTH) {
        this.relayPreviewFrame(ws, call, msg.sealed);
      }
      return;
    }
    if (routing?.parallel && from === call.callee && call.state === "ringing" && msg.type !== "call.answer") return;
    if (msg.type === "call.preview-answer") {
      const caller = this.rosterMembers().find((member) => member.id === call.caller);
      if (from !== call.callee || call.state !== "ringing" || caller?.kind !== "device") return;
    }
    if (msg.type === "call.answer") {
      if (from !== call.callee || call.state !== "ringing") return;
      if (routing?.parallel && !installationId) return;
      this.sql.exec("UPDATE calls SET state = 'accepted', answered_at = ?, sealed_offer = NULL WHERE id = ? AND state = 'ringing'", Date.now(), call.id);
      if (routing?.parallel && installationId) {
        this.sql.exec("UPDATE call_routing SET callee_installation=? WHERE call_id=?", installationId, call.id);
        this.notifyOtherInstallations(call.callee, installationId, call.id, "call.answered_elsewhere");
      }
    }
    const to = from === call.caller ? call.callee : call.caller;
    const only = to === call.caller ? routing?.caller_installation : routing?.callee_installation;
    this.sendToMember(to, { ...msg, from }, only);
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
    const seen = [...this.sql.exec<{ t: number }>(
      "SELECT MIN(MAX(last_seen, COALESCE(silent_notified_at, last_seen))) AS t FROM device_state WHERE last_seen IS NOT NULL",
    )][0]?.t;
    if (seen) candidates.push(seen + SILENT_MS);
    const lease = [...this.sql.exec<{ t: number }>("SELECT MIN(lease_until) AS t FROM locate_sessions WHERE state = 'active'")][0]?.t;
    if (lease) candidates.push(lease);
    const oldestLocation = [...this.sql.exec<{ t: number | null }>("SELECT MIN(measured_at) AS t FROM locations")][0]?.t;
    if (oldestLocation != null) candidates.push(oldestLocation + LOCATION_RETENTION_MS);
    if (candidates.length === 0) return;
    await this.ctx.storage.setAlarm(Math.max(Date.now() + 250, Math.min(...candidates)));
  }

  async alarm() {
    const now = Date.now();
    this.pruneLocations(now);
    // 30秒応答なし -> missed。
    const expired = [...this.sql.exec<CallRow>("SELECT * FROM calls WHERE state = 'ringing' AND created_at < ?", now - RING_TIMEOUT_MS)];
    for (const c of expired) {
      this.sql.exec("UPDATE calls SET state = 'ended', ended_at = ?, sealed_offer = NULL WHERE id = ?", now, c.id);
      this.sendToMember(c.caller, { type: "call.missed", callId: c.id, to: c.callee });
      this.sendToMember(c.callee, { type: "call.missed", callId: c.id, from: c.caller });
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
    this.sql.exec("UPDATE locate_sessions SET state = 'ended' WHERE state = 'active' AND MIN(lease_until, hard_until) <= ?", now);
    await this.scheduleNextAlarm();
  }
}

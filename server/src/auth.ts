import type { Env, Who } from "./env";
import { sha256Hex } from "./env";

const enc = new TextEncoder();

function b64url(bytes: ArrayBuffer | Uint8Array): string {
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  return btoa(String.fromCharCode(...u8)).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
}

function b64urlDecode(text: string): Uint8Array {
  const padded = text.replaceAll("-", "+").replaceAll("_", "/") + "===".slice((text.length + 3) % 4);
  return Uint8Array.from(atob(padded), (c) => c.charCodeAt(0));
}

async function hmacKey(secret: string): Promise<CryptoKey> {
  return crypto.subtle.importKey("raw", enc.encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign", "verify"]);
}

/** 親向けの自前 JWT (HS256)。設計書 3章「自前のトークンを発行」。 */
export async function issueParentJwt(env: Env, parentId: string, sub: string, pubs: { signPub: string; encPub: string },
  installationId?: string): Promise<string> {
  const header = b64url(enc.encode(JSON.stringify({ alg: "HS256", typ: "JWT" })));
  const payload = b64url(
    enc.encode(JSON.stringify({ pid: parentId, sub, ...pubs, installationId, exp: Math.floor(Date.now() / 1000) + 60 * 60 * 24 * 30 })),
  );
  const sig = await crypto.subtle.sign("HMAC", await hmacKey(requireSecret(env)), enc.encode(`${header}.${payload}`));
  return `${header}.${payload}.${b64url(sig)}`;
}

function requireSecret(env: Env): string {
  if (env.JWT_SECRET) return env.JWT_SECRET;
  if (env.DEV_AUTH === "1") return "local-dev-secret-change-me";
  throw new Error("JWT_SECRET is not configured");
}

async function verifyParentJwt(env: Env, token: string): Promise<{
  pid: string; sub: string; signPub?: string; encPub?: string; installationId?: string; expired: boolean;
} | null> {
  const parts = token.split(".");
  if (parts.length !== 3) return null;
  const ok = await crypto.subtle.verify(
    "HMAC",
    await hmacKey(requireSecret(env)),
    b64urlDecode(parts[2]) as BufferSource,
    enc.encode(`${parts[0]}.${parts[1]}`),
  );
  if (!ok) return null;
  try {
    const payload = JSON.parse(new TextDecoder().decode(b64urlDecode(parts[1]))) as {
      pid?: string;
      sub?: string;
      exp?: number;
      signPub?: string;
      encPub?: string;
      installationId?: string;
    };
    if (!payload.pid || !payload.sub || !Number.isSafeInteger(payload.exp) || !payload.exp) return null;
    return { pid: payload.pid, sub: payload.sub, signPub: payload.signPub, encPub: payload.encPub,
      installationId: payload.installationId, expired: payload.exp * 1000 < Date.now() };
  } catch {
    return null;
  }
}

/** Google ID トークンを検証して sub を返す。本番の親ログイン用。 */
export async function verifyGoogleIdToken(env: Env, idToken: string): Promise<{ sub: string; name: string } | null> {
  const allowed = (env.GOOGLE_CLIENT_IDS ?? "").split(",").map((s) => s.trim()).filter(Boolean);
  if (allowed.length === 0) return null;
  const res = await fetch(`https://oauth2.googleapis.com/tokeninfo?id_token=${encodeURIComponent(idToken)}`);
  if (!res.ok) return null;
  const info = (await res.json()) as { sub?: string; aud?: string; name?: string; exp?: string };
  if (!info.sub || !info.aud || !allowed.includes(info.aud)) return null;
  if (info.exp && Number(info.exp) * 1000 < Date.now()) return null;
  const subjects = (env.GOOGLE_ALLOWED_SUBJECTS ?? "").split(",").map((s) => s.trim()).filter(Boolean);
  if (subjects.length > 0 && !subjects.includes(info.sub)) {
    console.warn({ event: "google_login_subject_denied", sub: info.sub });
    return null;
  }
  return { sub: `google:${info.sub}`, name: info.name ?? "保護者" };
}

/** Authorization ヘッダから親 (JWT) / 端末 (端末トークン) を判定する。 */
export async function authenticate(req: Request, env: Env, checkExpiredSession = false): Promise<Who | null> {
  const header = req.headers.get("Authorization") ?? "";
  // WebSocket はブラウザ/OkHttp 都合でクエリでも受けられるようにする (ローカル検証用にも使う)
  const queryToken = new URL(req.url).searchParams.get("token");
  const token = header.startsWith("Bearer ") ? header.slice(7) : queryToken;
  if (!token) return null;

  if (token.split(".").length === 3) {
    const claims = await verifyParentJwt(env, token);
    if (!claims || (claims.expired && !checkExpiredSession)) return null;
    const row = await env.DB.prepare(
      "SELECT i.family_id FROM parents p LEFT JOIN parent_index i ON i.parent_id=p.parent_id WHERE p.parent_id=? AND p.oidc_sub=? LIMIT 1",
    ).bind(claims.pid, claims.sub).first<{ family_id: string | null }>();
    if (!row) return null;
    let installationActive: boolean | undefined;
    if (claims.installationId) {
      const installation = await env.DB.prepare(
        "SELECT active FROM guardian_installations WHERE id=? AND parent_id=? AND sign_pub=? AND enc_pub=?",
      ).bind(claims.installationId, claims.pid, claims.signPub, claims.encPub).first<{ active: number }>();
      if (installation) {
        installationActive = installation.active === 1;
      } else {
        const receipt = await env.DB.prepare(
          "SELECT 1 FROM guardian_link_receipts r JOIN guardian_installations i ON i.id=r.id " +
          "WHERE r.id=? AND r.parent_id=? AND r.sign_pub=? AND r.enc_pub=? AND r.expires_at>? AND i.active=1",
        ).bind(claims.installationId, claims.pid, claims.signPub, claims.encPub, Date.now()).first();
        if (!receipt) return null;
        installationActive = false;
      }
    } else {
      const migrated = await env.DB.prepare("SELECT 1 FROM guardian_device_accounts WHERE parent_id=?").bind(claims.pid).first();
      if (migrated) return null;
    }
    return { kind: "parent", id: claims.pid, sub: claims.sub, familyId: row.family_id,
      signPub: claims.signPub, encPub: claims.encPub, installationId: claims.installationId, installationActive,
      sessionExpired: claims.expired };
  }

  const hash = await sha256Hex(token);
  const row = await env.DB.prepare("SELECT device_id, family_id FROM device_index WHERE token_hash = ?")
    .bind(hash)
    .first<{ device_id: string; family_id: string }>();
  if (!row) return null;
  return { kind: "device", id: row.device_id, familyId: row.family_id };
}

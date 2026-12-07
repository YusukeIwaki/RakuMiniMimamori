import type { Env } from "./env";

export interface PushTarget {
  platform: string; // "android" | "ios"
  token: string;
}

// FCM / APNs への送信。プッシュの中身は callId と発信者 ID など最小限だけ (設計書 6章)。
// 資格情報が無い環境 (ローカル開発) では何も送らない。呼び出し側は WebSocket で
// つながっている相手にはそちらでも起床イベントを送るため、ローカルではそちらが届く。

let cachedGoogleToken: { token: string; expiresAt: number } | null = null;

function b64url(data: Uint8Array | string): string {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : data;
  return btoa(String.fromCharCode(...bytes)).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
}

function pemToDer(pem: string): Uint8Array {
  const body = pem.replace(/-----BEGIN [^-]+-----/, "").replace(/-----END [^-]+-----/, "").replaceAll(/\s+/g, "");
  return Uint8Array.from(atob(body), (c) => c.charCodeAt(0));
}

async function googleAccessToken(env: Env): Promise<string | null> {
  if (!env.FCM_SERVICE_ACCOUNT) return null;
  if (cachedGoogleToken && cachedGoogleToken.expiresAt > Date.now() + 60_000) return cachedGoogleToken.token;
  try {
    const sa = JSON.parse(env.FCM_SERVICE_ACCOUNT) as { client_email: string; private_key: string };
    const now = Math.floor(Date.now() / 1000);
    const unsigned = `${b64url(JSON.stringify({ alg: "RS256", typ: "JWT" }))}.${b64url(
      JSON.stringify({
        iss: sa.client_email,
        scope: "https://www.googleapis.com/auth/firebase.messaging",
        aud: "https://oauth2.googleapis.com/token",
        iat: now,
        exp: now + 3600,
      }),
    )}`;
    const key = await crypto.subtle.importKey(
      "pkcs8",
      pemToDer(sa.private_key) as BufferSource,
      { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
      false,
      ["sign"],
    );
    const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned));
    const jwt = `${unsigned}.${b64url(new Uint8Array(sig))}`;
    const res = await fetch("https://oauth2.googleapis.com/token", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: `grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer&assertion=${encodeURIComponent(jwt)}`,
    });
    if (!res.ok) {
      console.warn("FCM OAuth request failed", res.status);
      return null;
    }
    const body = (await res.json()) as { access_token: string; expires_in: number };
    cachedGoogleToken = { token: body.access_token, expiresAt: Date.now() + body.expires_in * 1000 };
    return body.access_token;
  } catch {
    console.warn("FCM OAuth token creation failed");
    return null;
  }
}

export async function sendFcm(env: Env, token: string, data: Record<string, string>): Promise<void> {
  const sent = await sendFcmMessage(env, { token, data, android: { priority: "HIGH", ttl: "30s" } });
  if (sent === false) console.warn("FCM send failed", data.type);
}

export async function sendOtaPush(env: Env, topic: string): Promise<boolean> {
  return await sendFcmMessage(env, { topic, data: { type: "ota_available" },
    android: { priority: "NORMAL", ttl: "86400s", collapse_key: "ota" } }) === true;
}

async function sendFcmMessage(env: Env, message: object): Promise<boolean | null> {
  const accessToken = await googleAccessToken(env);
  const projectId = env.FCM_PROJECT_ID;
  if (!accessToken || !projectId) return null;
  const response = await fetch(`https://fcm.googleapis.com/v1/projects/${projectId}/messages:send`, {
    method: "POST",
    headers: { Authorization: `Bearer ${accessToken}`, "Content-Type": "application/json" },
    body: JSON.stringify({ message }),
  });
  return response.ok;
}

async function apnsJwt(env: Env): Promise<string | null> {
  if (!env.APNS_KEY || !env.APNS_KEY_ID || !env.APNS_TEAM_ID) return null;
  try {
    const unsigned = `${b64url(JSON.stringify({ alg: "ES256", kid: env.APNS_KEY_ID }))}.${b64url(
      JSON.stringify({ iss: env.APNS_TEAM_ID, iat: Math.floor(Date.now() / 1000) }),
    )}`;
    const key = await crypto.subtle.importKey(
      "pkcs8",
      pemToDer(env.APNS_KEY) as BufferSource,
      { name: "ECDSA", namedCurve: "P-256" },
      false,
      ["sign"],
    );
    const sig = await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, key, new TextEncoder().encode(unsigned));
    return `${unsigned}.${b64url(new Uint8Array(sig))}`;
  } catch {
    return null;
  }
}

export async function sendApnsVoip(env: Env, token: string, data: Record<string, string>): Promise<void> {
  const jwt = await apnsJwt(env);
  if (!jwt || !env.APNS_BUNDLE_ID) return;
  // APNs は HTTP/2 必須。Workers の fetch が HTTP/2 で送るかは PoC で要確認 (設計書 3章)。
  await fetch(`https://api.push.apple.com/3/device/${token}`, {
    method: "POST",
    headers: {
      Authorization: `bearer ${jwt}`,
      "apns-topic": `${env.APNS_BUNDLE_ID}.voip`,
      "apns-push-type": "voip",
      "apns-priority": "10",
      "apns-expiration": "0",
    },
    body: JSON.stringify(data),
  });
}

export async function sendPush(env: Env, targets: PushTarget[], data: Record<string, string>): Promise<void> {
  await Promise.all(
    targets.map((t) => (t.platform === "ios" ? sendApnsVoip(env, t.token, data) : sendFcm(env, t.token, data))),
  );
}

export interface Env {
  FAMILY_HUB: DurableObjectNamespace;
  DB: D1Database;
  OTA_APKS: R2Bucket;
  OTA_ADMIN_TOKEN?: string;
  JWT_SECRET?: string;
  DEV_AUTH?: string; // "1" のときだけ /auth/dev を許可 (ローカル専用)
  GOOGLE_CLIENT_IDS?: string; // カンマ区切り。Google ID トークンの aud 検証用
  GOOGLE_ALLOWED_SUBJECTS?: string; // 設定時は指定された Google アカウント (sub) のみ許可
  FCM_SERVICE_ACCOUNT?: string; // サービスアカウント JSON 全文 (secret)
  FCM_PROJECT_ID?: string;
  APNS_KEY?: string; // .p8 の中身 (secret)。iPhone の親がいる場合のみ
  APNS_KEY_ID?: string;
  APNS_TEAM_ID?: string;
  APNS_BUNDLE_ID?: string; // VoIP は "<bundle>.voip" を topic にする
  CF_TURN_KEY_ID?: string;
  CF_TURN_API_TOKEN?: string;
  LOCAL_TURN_URLS?: string;
  LOCAL_TURN_USERNAME?: string;
  LOCAL_TURN_CREDENTIAL?: string;
}

export type Who =
  | { kind: "parent"; id: string; sub: string; familyId: string | null; signPub?: string; encPub?: string;
      installationId?: string; installationActive?: boolean; sessionExpired?: boolean }
  | { kind: "device"; id: string; familyId: string };

export function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

export async function sha256Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/** 端末公開鍵の指紋。Android 側 CryptoBox.fingerprint と同じ定義にする。 */
export async function fingerprint(signPub: string, encPub: string): Promise<string> {
  return sha256Hex(`${signPub}.${encPub}`);
}

export function randomCode(len = 8): string {
  const alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"; // 紛らわしい文字を除く
  const bytes = crypto.getRandomValues(new Uint8Array(len));
  return [...bytes].map((b) => alphabet[b % alphabet.length]).join("");
}

export function randomToken(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return btoa(String.fromCharCode(...bytes)).replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "");
}

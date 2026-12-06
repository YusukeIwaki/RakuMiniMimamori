import type { Env } from "./env";

/**
 * GET /ice-servers の中身。
 * 本番: Cloudflare Realtime TURN の短期資格情報を発行する (設計書 9章)。
 * ローカル: LOCAL_TURN_URLS があればホスト上の coturn を返し、無ければ STUN のみ。
 * エミュレータ2台はどちらも 10.0.2.15 で直接届かないため、ローカルでも TURN が要る。
 */
export async function iceServers(env: Env): Promise<unknown> {
  if (env.CF_TURN_KEY_ID && env.CF_TURN_API_TOKEN) {
    const res = await fetch(
      `https://rtc.live.cloudflare.com/v1/turn/keys/${env.CF_TURN_KEY_ID}/credentials/generate-ice-servers`,
      {
        method: "POST",
        headers: { Authorization: `Bearer ${env.CF_TURN_API_TOKEN}`, "Content-Type": "application/json" },
        body: JSON.stringify({ ttl: 3600 }),
      },
    );
    if (res.ok) {
      const body = (await res.json()) as { iceServers: unknown };
      return body.iceServers;
    }
  }
  const servers: unknown[] = [{ urls: ["stun:stun.cloudflare.com:3478", "stun:stun.l.google.com:19302"] }];
  const localUrls = (env.LOCAL_TURN_URLS ?? "").split(",").map((s) => s.trim()).filter(Boolean);
  if (localUrls.length > 0) {
    servers.push({
      urls: localUrls,
      username: env.LOCAL_TURN_USERNAME ?? "mimamori",
      credential: env.LOCAL_TURN_CREDENTIAL ?? "mimamori-local",
    });
  }
  return servers;
}

export const INVITE_TTL_MS = 10 * 60_000;
export const INVITE_CODE = /^[A-Za-z0-9_-]{43}$/;

export type InvitePhase = "requested" | "issued" | "claimed" | "approved";

export function canUseInvite(
  current: InvitePhase,
  expected: InvitePhase,
  expiresAt: number,
  now: number,
): boolean {
  return current === expected && now < expiresAt;
}

interface RosterMember {
  id: string;
  kind: string;
  name: string;
  signPub: string;
  encPub: string;
}

/** Untrusted roster text may only refer to identities already admitted to this family. */
export function rosterMatches(
  body: string,
  version: number,
  allowed: RosterMember[],
  required: string[],
): boolean {
  const [header, revision, ...lines] = body.split("\n");
  if (header !== "mimamori-keylist-v1" || revision !== `version=${version}`) return false;
  const members = new Map(allowed.map((member) => [member.id, member]));
  const seen = new Set<string>();
  for (const line of lines) {
    if (!line.startsWith("member=")) return false;
    const parts = line.slice(7).split("|");
    if (parts.length !== 6) return false;
    const [id, kind, , signPub, encPub] = parts;
    const member = members.get(id);
    if (!member || seen.has(id) || member.kind !== kind || member.signPub !== signPub || member.encPub !== encPub) {
      return false;
    }
    seen.add(id);
  }
  return required.every((id) => seen.has(id));
}

/** Web Crypto takes fixed-width ECDSA signatures. Android produces ASN.1 DER. */
export async function verifyGuardianRoster(body: string, signature: string, signPub: string): Promise<boolean> {
  try {
    const der = Uint8Array.from(atob(signature), (ch) => ch.charCodeAt(0));
    if (der[0] !== 0x30 || der[1] !== der.length - 2 || der.length > 72) return false;
    const raw = new Uint8Array(64);
    let cursor = 2;
    for (const offset of [0, 32]) {
      if (der[cursor++] !== 2) return false;
      const size = der[cursor++];
      let value = der.subarray(cursor, cursor + size);
      cursor += size;
      if (value.length !== size || size < 1 || size > 33 || value[0] & 0x80) return false;
      if (value.length > 1 && value[0] === 0) {
        if (!(value[1] & 0x80)) return false;
        value = value.subarray(1);
      }
      if (value.length > 32) return false;
      raw.set(value, offset + 32 - value.length);
    }
    if (cursor !== der.length) return false;
    const publicKey = Uint8Array.from(atob(signPub), (ch) => ch.charCodeAt(0));
    const key = await crypto.subtle.importKey("raw", publicKey, { name: "ECDSA", namedCurve: "P-256" }, false, ["verify"]);
    return await crypto.subtle.verify({ name: "ECDSA", hash: "SHA-256" }, key, raw, new TextEncoder().encode(body));
  } catch {
    return false;
  }
}

export function rosterIds(body: string | undefined): string[] {
  return body?.split("\n").filter((line) => line.startsWith("member=")).map((line) => line.slice(7).split("|")[0]) ?? [];
}

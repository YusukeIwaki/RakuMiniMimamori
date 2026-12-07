const appIds = {
  child: "io.github.yusukeiwaki.rakuminimimamori",
  parent: "io.github.yusukeiwaki.rakuminimimamori.parent",
} as const;
export type App = keyof typeof appIds;
export interface Release {
  packageName: string;
  versionCode: number;
  versionName: string;
  bytes: number;
  sha256: string;
}

export function readRelease(app: App, value: unknown): Release | null {
  if (!value || typeof value !== "object") return null;
  const { packageName, versionCode, versionName, bytes, sha256 } = value as Partial<Release>;
  if (packageName !== appIds[app] || typeof versionCode !== "number" || !Number.isSafeInteger(versionCode) ||
      versionCode < 1 || versionCode > 2_100_000_000 || typeof versionName !== "string" ||
      !versionName.trim() || versionName.length > 80 || /[\p{Cc}\p{Cf}]/u.test(versionName) || typeof bytes !== "number" ||
      !Number.isSafeInteger(bytes) || bytes < 1 || bytes > 500 * 1024 * 1024 ||
      typeof sha256 !== "string" || !/^[a-f0-9]{64}$/.test(sha256)) return null;
  return { packageName, versionCode, versionName, bytes, sha256 };
}

export function byteRange(header: string, size: number) {
  const match = /^bytes=(\d+)-(\d*)$/.exec(header);
  if (!match) return null;
  const offset = Number(match[1]);
  const requestedEnd = match[2] ? Number(match[2]) : size - 1;
  if (!Number.isSafeInteger(offset) || !Number.isSafeInteger(requestedEnd) || offset >= size || requestedEnd < offset) return null;
  const end = Math.min(requestedEnd, size - 1);
  return { offset, length: end - offset + 1 };
}

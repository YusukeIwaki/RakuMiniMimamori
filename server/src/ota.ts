import type { Env } from "./env";
import { json, sha256Hex } from "./env";
import { sendOtaPush } from "./push";

import { byteRange, readRelease, type App, type Release } from "./ota-release";

function apkName(release: Release) {
  return `${release.versionCode}-${release.sha256}.apk`;
}

function latestKey(app: App) {
  return `ota/${app}/latest.apk`;
}

function storedRelease(app: App, object: R2Object | null): Release | null {
  const raw = object?.customMetadata?.release;
  if (!object || !raw) return null;
  const release = readRelease(app, JSON.parse(raw));
  return release?.bytes === object.size ? release : null;
}

async function authorized(req: Request, env: Env): Promise<boolean> {
  if (!env.OTA_ADMIN_TOKEN || !req.headers.has("Authorization")) return false;
  const actual = await sha256Hex(req.headers.get("Authorization") ?? "");
  const expected = await sha256Hex(`Bearer ${env.OTA_ADMIN_TOKEN}`);
  let difference = 0;
  for (let i = 0; i < actual.length; i++) difference |= actual.charCodeAt(i) ^ expected.charCodeAt(i);
  return difference === 0;
}

async function publish(req: Request, env: Env, app: App): Promise<Response> {
  if (!await authorized(req, env)) return json({ error: "unauthorized" }, 401);
  const release = readRelease(app, await req.json().catch(() => null));
  if (!release) return json({ error: "invalid_release" }, 400);
  const bucket = env.OTA_APKS;
  const stageKey = `ota-staging/${app}/${apkName(release)}`;
  const key = latestKey(app);
  const previous = await bucket.head(key);
  const current = storedRelease(app, previous);
  if (current && release.versionCode <= current.versionCode &&
      (release.versionCode !== current.versionCode || release.sha256 !== current.sha256 ||
       release.bytes !== current.bytes || release.versionName !== current.versionName)) {
    await bucket.delete(stageKey);
    return json({ error: "version_must_increase" }, 409);
  }
  if (current?.versionCode !== release.versionCode) {
    const source = await bucket.get(stageKey);
    if (!source || source.size !== release.bytes) return json({ error: "apk_missing_or_wrong_size" }, 409);
    // Atomic replacement of the APK and its manifest metadata. The fixed-length stream
    // avoids reading the APK into Worker memory and the checksum verifies the staged bytes.
    const body = new FixedLengthStream(release.bytes);
    const saved = await Promise.all([
      bucket.put(key, body.readable, {
        onlyIf: previous ? { etagMatches: previous.etag } : { etagDoesNotMatch: "*" },
        customMetadata: { release: JSON.stringify(release) },
        sha256: release.sha256,
      }),
      source.body.pipeTo(body.writable),
    ]).then(([result]) => result);
    if (!saved) {
      await bucket.delete(stageKey);
      return json({ error: "concurrent_publish" }, 409);
    }
  }
  await bucket.delete(stageKey);
  if (env.DEV_AUTH === "1") return json({ release, push: "local" });
  const sent = await sendOtaPush(env, `mimamori-ota-${app}`).catch(() => false);
  // Republishing the exact same build is safe if FCM delivery could not be requested.
  return json({ release, push: sent ? "requested" : "failed" }, sent ? 200 : 502);
}

export async function otaRoute(req: Request, env: Env): Promise<Response | null> {
  const path = new URL(req.url).pathname;
  const admin = /^\/internal\/ota\/(child|parent)\/publish$/.exec(path);
  if (admin && req.method === "POST") return publish(req, env, admin[1] as App);
  const publicRoute = /^\/ota\/(child|parent)\/(latest\.json|[1-9]\d{0,9}-[a-f0-9]{64}\.apk)$/.exec(path);
  if (!publicRoute || req.method !== "GET") return null;
  const app = publicRoute[1] as App;
  const filename = publicRoute[2];
  const key = latestKey(app);
  const metadata = await env.OTA_APKS.head(key);
  const release = storedRelease(app, metadata);
  if (filename === "latest.json") {
    return new Response(release ? JSON.stringify(release) : null, { status: release ? 200 : 404, headers: {
      "Content-Type": "application/json", "Cache-Control": "no-store",
    } });
  }
  if (!metadata || !release || filename !== apkName(release)) return new Response(null, { status: 404 });
  const requested = req.headers.get("Range");
  const range = requested === null ? null : byteRange(requested, metadata.size);
  if (requested !== null && !range) {
    return new Response(null, { status: 416, headers: { "Content-Range": `bytes */${metadata.size}` } });
  }
  const apk = await env.OTA_APKS.get(key, {
    onlyIf: { etagMatches: metadata.etag }, ...(range ? { range } : {}),
  });
  if (!apk || !("body" in apk)) return new Response(null, { status: 503 });
  const headers = new Headers({
    "Accept-Ranges": "bytes", "Content-Type": "application/vnd.android.package-archive",
    "Content-Length": String(range?.length ?? metadata.size), "Cache-Control": "no-store, no-transform",
    "ETag": apk.httpEtag,
  });
  if (range) headers.set("Content-Range", `bytes ${range.offset}-${range.offset + range.length - 1}/${metadata.size}`);
  return new Response(apk.body, { status: range ? 206 : 200, headers });
}

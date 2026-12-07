#!/usr/bin/env python3
"""Validate a signed APK, stage it in R2, and request OTA distribution."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

SERVER = Path(__file__).resolve().parents[1] / "server"
BUCKET = "rakuminimimamori-ota"
PROD = "https://rakuminimimamori.yusukeiwaki.workers.dev"
LOCAL = "http://127.0.0.1:8787"
PACKAGE = "io.github.yusukeiwaki.rakuminimimamori"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def apk_metadata(apk, build_tools, app, remote):
    subprocess.run([build_tools / "apksigner", "verify", apk], check=True)
    aapt = build_tools / "aapt"
    badging = subprocess.check_output([aapt, "dump", "badging", apk], text=True)
    fields = subprocess.check_output([aapt, "dump", "xmltree", apk, "AndroidManifest.xml"], text=True)
    channel = re.search(r'A: android:name[^\n]*="mimamori\.ota\.channel"[^\n]*\n'
                        r'\s*A: android:value[^\n]*="(local|prod)"', fields)
    if not channel or channel[1] != ("prod" if remote else "local"):
        raise ValueError("APK flavor does not match the chosen destination")
    if remote and "application-debuggable" in badging:
        raise ValueError("Production OTA requires a signed, non-debuggable APK")
    package = next(line for line in badging.splitlines() if line.startswith("package:"))
    values = dict(re.findall(r"(\w+)='([^']*)'", package))
    expected = PACKAGE if app == "child" else f"{PACKAGE}.parent"
    if values.get("name") != expected:
        raise ValueError(f"APK package name must be {expected}")
    size = apk.stat().st_size
    code = int(values["versionCode"])
    if not 1 <= size <= 300 * 1024 * 1024:
        raise ValueError("APK exceeds the Wrangler upload size limit")
    if not 1 <= code <= 2_100_000_000:
        raise ValueError("Invalid versionCode")
    digest = hashlib.sha256()
    with apk.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return dict(packageName=expected, versionCode=code, versionName=values["versionName"],
                bytes=size, sha256=digest.hexdigest())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("app", choices=["child", "parent"])
    parser.add_argument("apk", type=lambda path: Path(path).resolve(strict=True))
    parser.add_argument("--remote", action="store_true", help="publish to production and send a real push")
    parser.add_argument("--persist-to", type=lambda path: Path(path).resolve(),
                        help="Wrangler local state directory, when different from the default")
    parser.add_argument("--url", help="Worker origin override")
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or Path.home() / "Library/Android/sdk"
    parser.add_argument("--build-tools", type=Path, default=Path(sdk) / "build-tools" / "35.0.0")
    args = parser.parse_args()
    token = os.getenv("OTA_ADMIN_TOKEN")
    if not token:
        parser.error("Set OTA_ADMIN_TOKEN in the environment")
    base = (args.url or (PROD if args.remote else LOCAL)).rstrip("/")
    origin = urlsplit(base)
    if (not origin.hostname or origin.username or origin.password or origin.query or origin.fragment or origin.path or
            (args.remote and (origin.scheme != "https" or args.persist_to)) or
            (not args.remote and (origin.scheme != "http" or origin.hostname not in ("localhost", "127.0.0.1", "::1")))):
        parser.error("--remote requires an HTTPS origin; local publishes require an HTTP loopback origin")

    release = apk_metadata(args.apk, args.build_tools, args.app, args.remote)
    key = f"ota-staging/{args.app}/{release['versionCode']}-{release['sha256']}.apk"
    command = ["npx", "--no-install", "wrangler", "r2", "object", "put", f"{BUCKET}/{key}",
               "--file", str(args.apk), "--remote" if args.remote else "--local"]
    if args.persist_to:
        command += ["--persist-to", str(args.persist_to)]
    # This command needs Cloudflare credentials, but only the publish request uses the admin token.
    subprocess.run(command, cwd=SERVER, check=True, env={k: v for k, v in os.environ.items() if k != "OTA_ADMIN_TOKEN"})
    request = Request(f"{base}/internal/ota/{args.app}/publish", data=json.dumps(release).encode(), headers={
        "Authorization": f"Bearer {token}", "Content-Type": "application/json",
        "User-Agent": "RakuMiniMimamori-OtaPublisher/1.0",
    }, method="POST")
    try:
        with build_opener(NoRedirect()).open(request, timeout=180) as result:
            print(result.read().decode())
    except HTTPError as error:
        sys.exit(f"Publish HTTP {error.code}: {error.read(4096).decode(errors='replace')}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))

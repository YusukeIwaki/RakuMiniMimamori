#!/usr/bin/env python3
"""uiautomator dump を読んで text/content-desc で要素をタップ・入力する小さな駆動ツール。

使い方:
  python3 scripts/drive_ui.py --device emulator-5554 --dump
  python3 scripts/drive_ui.py --device emulator-5554 --tap-text 開発用ログイン
  python3 scripts/drive_ui.py --device emulator-5554 --type-into "あなたの名前 (開発用ログイン)" Papa
  python3 scripts/drive_ui.py --device emulator-5556 --wait-text でんわボタン --timeout 60
  python3 scripts/drive_ui.py --device emulator-5556 --long-press-desc "でんわボタン Papa" --ms 1400
"""
import argparse
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ADB = os.environ.get("ADB", os.path.expanduser("~/Library/Android/sdk/platform-tools/adb"))


def adb(device: str, *args: str, check: bool = False) -> str:
    out = subprocess.run([ADB, "-s", device, *args], capture_output=True, text=True)
    if check and out.returncode != 0:
        raise RuntimeError(f"adb {' '.join(args)} failed: {out.stdout} {out.stderr}")
    return out.stdout


def dump(device: str) -> ET.Element | None:
    adb(device, "shell", "rm", "-f", "/sdcard/ui.xml")
    for _ in range(3):
        adb(device, "shell", "uiautomator", "dump", "/sdcard/ui.xml")
        xml = adb(device, "shell", "cat", "/sdcard/ui.xml")
        if "<hierarchy" in xml:
            try:
                return ET.fromstring(xml[xml.index("<hierarchy"):])
            except ET.ParseError:
                time.sleep(1)
        time.sleep(1)
    return None


def texts(root: ET.Element) -> list[str]:
    out: list[str] = []
    for node in root.iter("node"):
        for key in ("text", "content-desc"):
            value = node.attrib.get(key, "")
            if value and value not in out:
                out.append(value)
    return out


def find(root: ET.Element, needle: str, exact: bool = False) -> ET.Element | None:
    # まず完全一致を探し、なければ部分一致。(ヒント文にボタン名が含まれる等の誤タップ防止)
    for want_exact in (True, False) if not exact else (True,):
        for node in root.iter("node"):
            for key in ("content-desc", "text"):
                value = node.attrib.get(key, "")
                matched = (value == needle) if want_exact else (needle in value)
                if matched and node.attrib.get("bounds"):
                    return node
    return None


def center(node: ET.Element) -> tuple[int, int]:
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib["bounds"])
    assert m
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2


def tap(device: str, node: ET.Element) -> None:
    x, y = center(node)
    adb(device, "shell", "input", "tap", str(x), str(y))


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--device", required=True)
    p.add_argument("--dump", action="store_true")
    p.add_argument("--tap-text")
    p.add_argument("--tap-desc")
    p.add_argument("--long-press-desc")
    p.add_argument("--ms", type=int, default=1400)
    p.add_argument("--type-into", nargs=2, metavar=("DESC", "TEXT"))
    p.add_argument("--wait-text")
    p.add_argument("--timeout", type=int, default=30)
    p.add_argument("--swipe-up", action="store_true")
    args = p.parse_args()
    device = args.device

    if args.swipe_up:
        adb(device, "shell", "input", "swipe", "500", "1600", "500", "600", "300")
        return 0

    if args.wait_text:
        deadline = time.time() + args.timeout
        while time.time() < deadline:
            root = dump(device)
            if root is not None and find(root, args.wait_text) is not None:
                print(f"FOUND: {args.wait_text}")
                return 0
            time.sleep(2)
        print(f"NOT FOUND: {args.wait_text}")
        root = dump(device)
        if root is not None:
            print("\n".join(texts(root)))
        return 1

    root = dump(device)
    if root is None:
        print("uiautomator dump failed", file=sys.stderr)
        return 1
    if args.dump:
        print("\n".join(texts(root)))
        return 0

    needle = args.tap_text or args.tap_desc or args.long_press_desc or (args.type_into[0] if args.type_into else None)
    if needle is None:
        print("nothing to do", file=sys.stderr)
        return 2
    node = find(root, needle)
    if node is None:
        # スクロールしてからもう一度探す
        adb(device, "shell", "input", "swipe", "500", "1600", "500", "600", "300")
        time.sleep(1)
        root = dump(device)
        if root is not None:
            node = find(root, needle)
    if node is None:
        print(f"element not found: {needle}")
        if root is not None:
            print("\n".join(texts(root)))
        return 1

    if args.long_press_desc:
        # input swipe は長押し判定が不安定なため motionevent で押したまま待つ
        x, y = center(node)
        adb(device, "shell", "input", "motionevent", "DOWN", str(x), str(y))
        time.sleep(args.ms / 1000)
        adb(device, "shell", "input", "motionevent", "UP", str(x), str(y))
        print(f"long pressed {needle}")
        return 0
    tap(device, node)
    if args.type_into:
        time.sleep(0.6)
        adb(device, "shell", "input", "keyevent", "KEYCODE_MOVE_END")
        adb(device, "shell", "input", "keyevent", *(["67"] * 30))
        text = args.type_into[1].replace(" ", "%s")
        adb(device, "shell", "input", "text", text)
        adb(device, "shell", "input", "keyevent", "KEYCODE_BACK")
        print(f"typed into {needle}")
    else:
        print(f"tapped {needle}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env bash
# ローカル対向環境: wrangler dev (Miniflare) + coturn + エミュレータ2台
# 使い方:
#   scripts/run-local.sh server    # サーバーと TURN だけ起動 (フォアグラウンド。Ctrl+C で停止)
#   scripts/run-local.sh build     # local flavor の APK を2つビルド
#   scripts/run-local.sh install   # 起動中のエミュレータ2台へ入れる (5554=保護者, 5556=子ども)
#   scripts/run-local.sh emu       # エミュレータ2台を起動するコマンドを表示 (環境差があるため手動実行)
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
ADB=${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}

case "${1:-}" in
  server)
    cd server
    [ -f .dev.vars ] || cp .dev.vars.example .dev.vars
    [ -d node_modules ] || npm install
    npm run d1:local || true
    # coturn (エミュレータ2台は 10.0.2.15 同士で直接届かないため TURN 中継が要る)
    if command -v turnserver >/dev/null; then
      turnserver -c "$ROOT/tools/turnserver.conf" &
      TURN_PID=$!
      trap 'kill $TURN_PID 2>/dev/null || true' EXIT
    else
      echo "coturn が見つかりません: brew install coturn" >&2
    fi
    npm run dev
    ;;
  build)
    echo "sdk.dir=$HOME/Library/Android/sdk" > android/local.properties
    (cd android && ./gradlew :child:assembleLocalDebug :parent:assembleLocalDebug)
    ls -la android/child/build/outputs/apk/local/debug/child-local-debug.apk \
           android/parent/build/outputs/apk/local/debug/parent-local-debug.apk
    ;;
  install)
    CHILD=${CHILD_SERIAL:-emulator-5556}
    PARENT=${PARENT_SERIAL:-emulator-5554}
    "$ADB" -s "$CHILD" install -r android/child/build/outputs/apk/local/debug/child-local-debug.apk
    "$ADB" -s "$PARENT" install -r android/parent/build/outputs/apk/local/debug/parent-local-debug.apk
    for p in RECORD_AUDIO ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION POST_NOTIFICATIONS WRITE_SECURE_SETTINGS; do
      "$ADB" -s "$CHILD" shell pm grant io.github.yusukeiwaki.rakuminimimamori android.permission.$p || true
    done
    for p in RECORD_AUDIO CAMERA POST_NOTIFICATIONS; do
      "$ADB" -s "$PARENT" shell pm grant io.github.yusukeiwaki.rakuminimimamori.parent android.permission.$p || true
    done
    "$ADB" -s "$CHILD" shell settings put secure location_mode 3
    "$ADB" -s "$CHILD" shell am start -n io.github.yusukeiwaki.rakuminimimamori/.SetupActivity
    "$ADB" -s "$PARENT" shell am start -n io.github.yusukeiwaki.rakuminimimamori.parent/.MainActivity
    echo "子ども=$CHILD 保護者=$PARENT に入りました"
    ;;
  emu)
    cat <<'EOF'
# この Mac では GPU auto (Host Vulkan) で起動が固まるため swiftshader_indirect を指定する。
# AVD 名は手元のものに合わせて変えてください (android emulator list)。
~/Library/Android/sdk/emulator/emulator -avd oyobidashi_openai_review -port 5554 -no-window -gpu swiftshader_indirect -no-snapshot-load -no-boot-anim -netfast &
~/Library/Android/sdk/emulator/emulator -avd small_phone              -port 5556 -no-window -gpu swiftshader_indirect -no-snapshot-load -no-boot-anim -netfast &
# 起動確認:
~/Library/Android/sdk/platform-tools/adb devices
EOF
    ;;
  *)
    echo "usage: $0 {server|build|install|emu}" >&2
    exit 2
    ;;
esac

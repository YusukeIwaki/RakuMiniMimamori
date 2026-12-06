# ローカル開発・対向確認ガイド

毎回リリースビルドして本番で接続試験しなくてよいよう、すべてをローカルで回せるようにしてあります。

```
Mac 上: wrangler dev (Miniflare) :8787  + coturn :3478
エミュレータ: 保護者 emulator-5554 / 子ども emulator-5556 (どちらも http://10.0.2.2:8787 へ)
```

## 事前準備（このMacで確認したもの）

- Node 23 / npm、`server/` で `npm install`（wrangler が入ります）
- OpenJDK 17: `brew install openjdk@17`（`JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home`）
- coturn: `brew install coturn`（設定は [tools/turnserver.conf](../tools/turnserver.conf)）
- Android SDK（`~/Library/Android/sdk`、platforms 35 必須）と AVD 2つ
- `android/local.properties` に `sdk.dir=...`（`scripts/run-local.sh build` が書きます）

Cloudflare のローカル開発は <https://developers.cloudflare.com/workers/local-development/>
のとおり `wrangler dev` が Miniflare（workerd）上で Workers・D1・Durable Objects を
ローカル実行します。状態は `server/.wrangler/state` に残ります（消せば初期化）。

## 起動手順

```sh
# 1) サーバーと TURN（フォアグラウンドのままにしておく）
scripts/run-local.sh server
#   - server/.dev.vars が無ければ .dev.vars.example から複製 (DEV_AUTH=1, ローカル TURN 情報)
#   - D1 ローカルスキーマ適用、coturn 起動、wrangler dev --local --ip 0.0.0.0 --port 8787

# 2) ビルドとインストール（エミュレータ2台が起動していること）
scripts/run-local.sh build
scripts/run-local.sh install   # 権限付与と両アプリ起動まで行います

# 3) 手順
#   保護者: 名前を入れて「開発用ログイン」(family が自動で作られます)
#   子ども: QR とコード・指紋が出ています
#   保護者: 「ペアリングコード (手入力)」と「指紋の先頭」に入れて「コードでペアリング」
```

エミュレータはこのMacでは GPU auto（Host Vulkan）で起動が固まったため、
`scripts/run-local.sh emu` が表示する `-gpu swiftshader_indirect` 付きのコマンドで
直接起動するのが確実です（操作自体は `android` CLI / adb どちらでも同じです）。
実機で試す場合は `SERVER_BASE`（各アプリの local flavor）を PC の LAN IP に変え、
子ども側 `src/local/res/xml/network_security_config.xml` の許可ドメインに足してください。

## ローカルと本番で違うところ（local flavor の割り切り）

| 対象 | local（開発用に代替） | prod（設計書どおり） |
|---|---|---|
| 端末を起こす経路 | FCM が無い代わりに WebSocket 常時接続で起床イベントを受ける（`push/Wakeup.kt`） | FCM 高優先度（子ども）/ FCM + self-managed ConnectionService（親） |
| 親ログイン | 名前だけの開発ログイン `POST /auth/dev`（`DEV_AUTH=1` のときだけ有効）＋ Google ID トークン貼り付け欄 | Google サインインの ID トークンをサーバーが検証（`/auth/google` 実装済み。画面取得は Credential Manager を接続すること） |
| TURN | ホスト上の coturn（`LOCAL_TURN_URLS`）。エミュレータ同士は `10.0.2.15` 同士で直接届かないため必須 | Cloudflare Realtime TURN の短期資格情報 |
| 生存報告の間隔 | 1分（対向確認を速めるため） | 15分 |
| キオスク制限 | adb 停止・インストール禁止系は付けない（`PolicyManager.LOCAL_SKIPPED`） | 設計書5章の全制限＋ `ADB_ENABLED=0` |
| 通信 | `http://10.0.2.2:8787` 明文許可はこのドメインだけ | `https://` / `wss://` のみ |

暗号（HPKE/ECDSA、ペアリングの指紋・MAC、鍵リスト、再送チェック）、通話の流れ、
位置リース、メンテナンスの署名検証、キオスクの中核（ロックタスク、ユーザー制限）は
両 flavor で同じコードです。ローカルで通れば本番でも同じ経路が動きます。

## 確認済みの対向フロー（エミュレータ2台）

2026-12-06 にこのMacで実施:

- ペアリング: 指紋照合＋一時コード MAC を通って子どもが見守り画面へ、親に電池・モードが表示
- 通話: 子→親（1秒長押し）、親→子とも WebRTC が `CONNECTED`（coturn 中継）、通話タイマー表示、両方向の切断
- 位置: `adb emu geo fix` の座標が親の地図（OSM）にライブ表示、移動に追従、地図を閉じると子どもの測位が停止し表示も消える
- 設定: 自動応答 ON（3秒）を送ると子どもが `config v2 applied`、次の着信が無操作で自動応答
- 不在: 30秒でサーバーが missed にし、子ども画面が「おうちのひとに しらせたよ」に
- バッテリーセーバー: `settings put global low_power 1` をアプリが検知し `low_power 0` を書き戻して解除
- Device Owner: 捨てAVDで `dpm set-device-owner` → ロックタスク `LOCKED`・ユーザー制限適用・
  HOME/履歴で抜けられない → 署名付き遠隔要求でメンテナンス（解除）→ 端末上の「見守りに戻る」で再ロック →
  再起動後も見守り画面でロックされたまま起動

サーバー単体は `python3 scripts/smoke_server.py`（サーバー起動中に実行）でも確認できます。

## UI の自動駆動

`scripts/drive_ui.py` が uiautomator dump から text/content-desc で要素を操作します。

```sh
python3 scripts/drive_ui.py --device emulator-5554 --dump
python3 scripts/drive_ui.py --device emulator-5556 --long-press-desc "でんわボタン Papa" --ms 1500
```

注意: 長押しは `input swipe` だと判定が不安定だったため `input motionevent DOWN/UP` を使っています。
画面が消灯しているとタップが届かないので、必要なら `input keyevent 224` で点灯させてください。

## 本番デプロイ

```sh
cd server
npx wrangler d1 create mimamori          # 出た database_id を wrangler.jsonc に記入
npx wrangler d1 execute mimamori --remote --file=schema/d1.sql
npx wrangler secret put FCM_SERVICE_ACCOUNT   # Firebase サービスアカウント JSON 全文
npx wrangler secret put FCM_PROJECT_ID
npx wrangler secret put CF_TURN_KEY_ID        # Realtime TURN キー
npx wrangler secret put CF_TURN_API_TOKEN
npx wrangler secret put JWT_SECRET
# iPhone の親がいる場合: APNS_KEY / APNS_KEY_ID / APNS_TEAM_ID / APNS_BUNDLE_ID
npx wrangler deploy
```

- `DEV_AUTH` は本番に絶対に設定しない（未設定なら `/auth/dev` は 404 になります）。
- 両アプリの prod flavor の `SERVER_BASE` をデプロイ先 URL に変更し、
  Firebase プロジェクトの `google-services.json` を `android/child/` と `android/parent/` に置いてビルドします。
- 子ども端末の初期セットアップ（Device Owner 化、`WRITE_SECURE_SETTINGS` 付与、
  バッテリーセーバー無効化、deviceidle 白名单、位置情報 ON）は設計書10章の adb 手順どおりです。

## 未実施・実機で要確認（設計書11章の PoC 項目）

- Rakuten Mini 実機（Android 9）での FCM 高優先度による Doze 中の起床と着信までの時間
- データ通信専用 eSIM どうしでの Cloudflare TURN 経由の音質・遅延
- `low_power` 書き戻しでバッテリーセーバーが解除できるか（エミュレータでは解除できた。機種依存）
- Durable Object の実配置（apac-ne）と往復時間
- iPhone の親向け APNs VoIP 送信（実装はあるが資格情報が無く未検証）と iOS 版アプリ自体
- 音声の主観品質（エミュレータ間の接続成立までは確認。実音声は実機どうしで確認すること）

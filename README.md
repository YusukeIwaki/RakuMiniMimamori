# RakuMiniMimamori（子ども見守り端末 / Rakuten Mini・Android 9）

設計書（`子ども見守り端末（Rakuten Mini Android 9）設計書.pdf`）の実装です。
システムは **子ども端末アプリ・保護者アプリ・サーバー** の3つで構成されます。

- 子ども端末は Device Owner のロックタスク（キオスク）で固定し、登録した親とだけ
  WebRTC 音声通話ができます。親が地図を開いたときだけ高頻度測位し、リースが切れたら
  端末が自分で止めます。見守りを抜ける操作は端末上になく、保護者アプリからの
  署名付き要求だけでメンテナンスモードに入ります。
- 通話の合図・設定・位置は端末間で署名＋HPKE封緘されます。サーバー（Cloudflare
  Workers / Durable Objects / D1 / Realtime TURN）は中身を読めず、すり替えもできません。

## Rakuten Mini 実機の初期セットアップ

### 1. 子ども用 APK を用意する

公開済みの本番版は、PC のターミナルで次のコマンドを実行すると `child-prod-release.apk` として取得できます。`curl` と `jq` を使います。

```sh
ota_url=https://rakuminimimamori.yusukeiwaki.workers.dev/ota/child
apk_name=$(curl -fsS "$ota_url/latest.json" | jq -er '"\(.versionCode)-\(.sha256).apk"') &&
  curl -fL "$ota_url/$apk_name" -o child-prod-release.apk
```

自分でビルドする場合は、Firebase の設定を用意し、本番リリース手順の `:child:assembleProdRelease` で子ども用 APK をビルドします。今後の OTA 更新に備えて、配布用の鍵で署名した APK を初回から使ってください。[Android OTA 配布の本番リリース手順](docs/OTA.md#本番リリース)

### 2. Rakuten Mini を USB で接続する

1. Android 9 の初期設定をホーム画面まで進めます。Wi-Fi などでインターネットにつなぎ、Google アカウントの追加やバックアップからの復元はスキップします。Device Owner の設定には、端末にアカウント、追加ユーザー、仕事用プロファイルがない状態が必要です。[Android Enterprise の手順](https://developer.android.com/work/guide#provision_a_fully_managed_device)
2. PC に [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools) を用意し、ターミナルから `adb` を実行できるようにします。
3. Rakuten Mini の「設定 → 端末情報 → ビルド番号」を7回タップします。「設定 → システム → 詳細設定 → 開発者向けオプション」で「USB デバッグ」をオンにします。[Android の開発者向けオプション](https://developer.android.com/studio/debug/dev-options?hl=ja)
4. データ通信対応の USB ケーブルで PC につなぎ、端末に出る「USB デバッグを許可しますか？」を許可します。

```sh
adb devices -l
```

Rakuten Mini の行が `device` になっていることを確認し、行頭のシリアル番号を控えます。`unauthorized` の場合は端末の画面をロック解除して許可ダイアログを確認します。端末が表示されない場合は、USB デバッグの設定とケーブルを確認します。

### 3. APK をインストールして Device Owner に設定する

次のコマンドの `REPLACE_WITH_SERIAL` を控えたシリアル番号に置き換えます。自分でビルドした場合は、APK のパスも置き換えます。

```sh
serial=REPLACE_WITH_SERIAL
pkg=io.github.yusukeiwaki.rakuminimimamori

adb -s "$serial" install ./child-prod-release.apk
adb -s "$serial" shell dpm set-device-owner "$pkg/.AdminReceiver"
adb -s "$serial" shell dumpsys device_policy
```

インストールと `dpm` がそれぞれ `Success` を返し、`dumpsys` の `Device Owner` 欄にパッケージ `io.github.yusukeiwaki.rakuminimimamori` と管理コンポーネント `AdminReceiver` が表示されることを確認します。アカウントやユーザーが残っているというエラーが出たら、端末の設定でアカウント、追加ユーザー、仕事用プロファイルを確認してから `dpm` を再実行します。

続けて、位置情報とバッテリーの初期設定を行います。本番版はペアリング後に見守りモードへ入り、USB デバッグを無効にします。以下の設定を先に済ませてください。

```sh
adb -s "$serial" shell pm grant "$pkg" android.permission.WRITE_SECURE_SETTINGS
adb -s "$serial" shell settings put secure location_mode 3
adb -s "$serial" shell settings put global low_power 0
adb -s "$serial" shell dumpsys deviceidle whitelist +"$pkg"
```

### 4. 保護者アプリとペアリングする

Rakuten Mini で子どもアプリを開き、表示された権限を許可します。別の端末で本番の保護者アプリにログインし、メニューの「子ども端末のQRを読み取る」で Rakuten Mini に表示された QR を読み取ります。ペアリング後、Rakuten Mini が見守り画面に切り替わり、ホームや履歴の操作で画面を抜けられないことを確認します。

## まずローカルで動かす（リリースビルド不要）

本番サーバーに接続試験しなくてよいよう、**エミュレータ2台＋ローカルサーバーで
全機能が対向確認できる**構成にしてあります。詳しくは [docs/LOCAL_DEV.md](docs/LOCAL_DEV.md)。

```sh
# 1) サーバー (wrangler dev = Miniflare が Workers/D1/Durable Objects を丸ごとローカル実行) と TURN (coturn)
scripts/run-local.sh server        # 別ターミナルのままにしておく。http://127.0.0.1:8787

# 2) APK をビルド (local flavor)
scripts/run-local.sh build

# 3) エミュレータ2台を起動してインストール (起動コマンドは scripts/run-local.sh emu)
scripts/run-local.sh install
```

あとは保護者アプリで「開発用ログイン」→ 子ども端末のQR（エミュレータでは画面表示の
コード＋指紋を手入力）でペアリングすれば、双方向通話・現在地・地図ライブ測位・
設定配信・自動応答・遠隔メンテナンスがそのまま確認できます。

## 構成

| ディレクトリ | 中身 |
|---|---|
| [server/](server/) | Cloudflare Workers（TypeScript）。Worker `rakuminimimamori`、FamilyHub Durable Object（SQLite）、D1 `rakuminimimamori` |
| [android/shared/](android/shared/) | 両アプリ共通: HPKE/ECDSA（CryptoBox）、API、シグナリング、WebRTC CallEngine |
| [android/child/](android/child/) | 子ども端末アプリ `io.github.yusukeiwaki.rakuminimimamori`（Device Owner / キオスク / 位置リース） |
| [android/parent/](android/parent/) | 保護者アプリ `io.github.yusukeiwaki.rakuminimimamori.parent`（管理画面 / 地図 / ConnectionService） |
| [scripts/](scripts/) | ローカル起動、サーバー API スモーク（`smoke_server.py`）、UI 駆動（`drive_ui.py`） |
| [tools/](tools/) | ローカル用 coturn 設定 |
| [docs/](docs/) | ローカル開発（[LOCAL_DEV.md](docs/LOCAL_DEV.md)）、[Android OTA 配布](docs/OTA.md)、暗号プロトコル（[PROTOCOL.md](docs/PROTOCOL.md)） |

flavor は `local`（開発: `http://10.0.2.2:8787`、FCM の代わりに WebSocket 常時接続、
開発用ログイン）と `prod`（本番: FCM 起床、平常時は無接続）の2つです。どちらも
キオスク中は USB デバッグの設定を維持します。暗号・通話・ポリシーの核は共通です。

## 本番に出すとき

[docs/LOCAL_DEV.md](docs/LOCAL_DEV.md) の「本番デプロイ」を参照してください。
要約: D1 を作って `wrangler.jsonc` の id を差し替え、Realtime TURN キーと
Firebase サービスアカウントを secret に登録し `wrangler deploy`。両アプリに
`google-services.json` を置いて prod flavor をビルドし（置いた場合だけ
google-services プラグインが有効になります）、`SERVER_BASE` をデプロイ先に変えます。
子ども端末は [Rakuten Mini 実機の初期セットアップ](#rakuten-mini-実機の初期セットアップ) に沿って Device Owner に設定します。

設計からの変更点（DHKEM を X25519 → P-256、測位を Fused → LocationManager、
地図を OpenStreetMap 等）は [docs/PROTOCOL.md](docs/PROTOCOL.md) と
[docs/LOCAL_DEV.md](docs/LOCAL_DEV.md) に理由つきで書いてあります。

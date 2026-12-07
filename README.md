# RakuMiniMimamori（子ども見守り端末 / Rakuten Mini・Android 9）

設計書（`子ども見守り端末（Rakuten Mini Android 9）設計書.pdf`）の実装です。
システムは **子ども端末アプリ・保護者アプリ・サーバー** の3つで構成されます。

- 子ども端末は Device Owner のロックタスク（キオスク）で固定し、登録した親とだけ
  WebRTC 音声通話ができます。親が地図を開いたときだけ高頻度測位し、リースが切れたら
  端末が自分で止めます。見守りを抜ける操作は端末上になく、保護者アプリからの
  署名付き要求だけでメンテナンスモードに入ります。
- 通話の合図・設定・位置は端末間で署名＋HPKE封緘されます。サーバー（Cloudflare
  Workers / Durable Objects / D1 / Realtime TURN）は中身を読めず、すり替えもできません。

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
開発用ログイン、adb を止めないキオスク制限）と `prod`（本番: FCM 起床、平常時は無接続、
全制限）の2つです。暗号・通話・ポリシーの核は共通です。

## 本番に出すとき

[docs/LOCAL_DEV.md](docs/LOCAL_DEV.md) の「本番デプロイ」を参照してください。
要約: D1 を作って `wrangler.jsonc` の id を差し替え、Realtime TURN キーと
Firebase サービスアカウントを secret に登録し `wrangler deploy`。両アプリに
`google-services.json` を置いて prod flavor をビルドし（置いた場合だけ
google-services プラグインが有効になります）、`SERVER_BASE` をデプロイ先に変えます。
子ども端末は設計書10章の adb 手順で Device Owner 化します。

設計からの変更点（DHKEM を X25519 → P-256、測位を Fused → LocationManager、
地図を OpenStreetMap 等）は [docs/PROTOCOL.md](docs/PROTOCOL.md) と
[docs/LOCAL_DEV.md](docs/LOCAL_DEV.md) に理由つきで書いてあります。

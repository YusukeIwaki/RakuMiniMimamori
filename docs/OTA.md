# Android APK の OTA 配布

子ども・保護者アプリの直接配布版が対象です。端末には最初にOTA対応版を入れます。上書き更新には、現在インストール済みのAPKと同じ署名鍵が必要です。開発用のデバッグ鍵で入れた端末に、別の鍵で署名したリリースAPKを上書きすることはできません。

公開すると子ども・保護者それぞれのFCMトピックに通知を送ります。受信後にWorkManagerがダウンロードを開始します。端末の省電力制御によって通知や実行が遅れる場合に備え、アプリ起動時と6時間ごとにも更新を確認します。ダウンロード済みのバイトは端末の非公開領域に保持し、通信復旧後はHTTP Rangeで続きから取得します。APKのSHA-256・パッケージ・バージョン・署名を確認します。

- 子ども端末ではDevice Ownerが確認画面なしでインストールします。着信中・発信中・通話中は待機し、通話終了後に再試行します。
- 保護者端末ではホーム画面を開いたときに更新を案内します。最初の更新では、Androidの設定でアプリからのインストールを許可する必要があります。以降も更新ごとに利用者が確認します。

## Cloudflare の初期設定

既存の `FCM_PROJECT_ID` と `FCM_SERVICE_ACCOUNT` を使います。サーバーのディレクトリで以下を一度実行します。

```sh
npx wrangler r2 bucket create rakuminimimamori-ota
npx wrangler r2 bucket lifecycle add rakuminimimamori-ota expire-ota-staging ota-staging/ \
  --expire-days 1 --abort-multipart-days 1
npx wrangler secret put OTA_ADMIN_TOKEN
npm run deploy
```

R2に恒久保存するAPKは子ども・保護者それぞれ最新1個です。Workerは各アプリの最新オブジェクトをメタデータごと置き換え、ステージング用オブジェクトを削除します。中断で残ったステージング用オブジェクトもライフサイクルで期限切れになります。APKの取得は公開URLから行い、配信開始には管理用トークンが必要です。公開URLはバージョンとハッシュで区別され、旧版は差し替え後に取得できなくなります。旧コードに戻す必要があるときは、より大きい `versionCode` で再ビルドします。

## 本番リリース

前回より大きい `releaseVersionCode` を指定します。必要なアプリだけビルド・公開できます。

```sh
cd android
./gradlew :child:assembleProdRelease :parent:assembleProdRelease \
  -PreleaseVersionCode=2 -PreleaseVersionName=0.2.0
```

生成された `*-prod-release-unsigned.apk` をAndroid SDKの `apksigner sign --ks … --out …` で各アプリの配布鍵を使って署名します。リポジトリのルートで `OTA_ADMIN_TOKEN` を環境変数に設定し、必要な方を実行します。

```sh
scripts/publish-ota.py child /path/to/child-release.apk --remote
scripts/publish-ota.py parent /path/to/parent-release.apk --remote
```

公開コマンドはAPKの署名・パッケージ・配布先・デバッグ可否を確認します。FCM要求だけが失敗した場合、最新APKは取得可能な状態です。同じAPKで公開コマンドを再実行すると通知を再要求できます。

## ローカル対向試験

[scripts/run-local.sh](../scripts/run-local.sh) のサーバー起動手順でMiniflareのR2を使用できます。既存の `server/.dev.vars` を使っているときは `OTA_ADMIN_TOKEN` を追記します。エミュレータに同じデバッグ鍵の `localDebug` を入れ、次の `versionCode` で同じフレーバーを再ビルドします。子ども端末のサイレント更新を確認する際はDevice Ownerを設定します。

```sh
export OTA_ADMIN_TOKEN=local-ota-test
scripts/publish-ota.py child android/child/build/outputs/apk/local/debug/child-local-debug.apk
scripts/publish-ota.py parent android/parent/build/outputs/apk/local/debug/parent-local-debug.apk
```

ローカル版はアプリプロセスの起動や定期チェックで新しいAPKを取りに行きます。ローカル公開でFCMは送信しません。単体テストはAndroidで `./gradlew :ota:testDebugUnitTest :shared:testDebugUnitTest`、サーバーで `npm test` を実行します。

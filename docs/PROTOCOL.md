# 暗号プロトコル（wire 形式）と設計からの変更点

## 鍵

- 各端末・各保護者は初回に **署名用と暗号化用の2つの P-256 鍵ペア**を端末内で作る。
  公開鍵の wire 形式は HPKE の非圧縮点（65B）を Base64 化したもの。
- 指紋 = `SHA-256("<signPub>.<encPub>")` の16進（サーバー `fingerprint()` と同一定義）。
- 秘密鍵は Android Keystore のマスター鍵（AES-256-GCM）で包んで端末内に保存し、外に出さない。

## HPKE（RFC 9180 Base モード、単発）

スイート: **DHKEM(P-256, HKDF-SHA256) / HKDF-SHA256 / AES-256-GCM**、`info = "mimamori/v1"`、
AAD はメッセージ種別文字列。出力は `enc(65B) || ciphertext` を Base64 化。

> 設計書は DHKEM(X25519)＋Tink 指定でしたが、Android 9 の JCA には X25519 がありません。
> HPKE の正規スイートである P-256 KEM（KEM id 0x0010）に置き換え、`Hpke.kt` で
> RFC 9180 のテストベクタ **A.3.1**（shared_secret / key / base_nonce / 暗号文まで一致）を
> ユニットテストで突き合わせています。将来の iOS 版は CryptoKit の
> `P256_SHA256_AES_GCM_256` と相互運用できます。Tink 本体は使っていませんが、
> 「Keystore のマスター鍵で鍵素材を包む」保管形態は設計書どおりです。

## 署名付き封緘エンベロープ（SealedEnvelope）

通話の合図・設定・メンテナンス要求・位置はすべて次の形で送る:

1. `payload = {"v":1,"kind":...,"callId":...,"seq":...,"ts":...,"body":{...}}`（JSON文字列）
2. `sig = ECDSA-P256/SHA-256(payload)` … `envelope = {"from":送信者ID,"payload":payload,"sig":...}`
3. envelope 全体を受信者の暗号化公開鍵で HPKE 封緘（AAD = kind）

受信側は復号後に「信頼済み鍵での署名検証」「kind 一致」「ts が前後5分以内」
「seq が単調増加（from+kind+callId ごと）」をすべて通ったものだけ処理します。
kind は `call.offer / call.answer / call.ice / call.end / config / maintenance / locate.request / location.fix`。
offer/answer の署名が DTLS フィンガープリントを守るため、サーバーや TURN は音声の中間者になれません。

## ペアリングと鍵リスト

- 子ども端末の QR = `mimamori://pair?code=<一時コード>&deviceId=...&fp=<指紋>&name=...`
- 親はサーバーから返る端末公開鍵の指紋が QR と一致することだけを根拠に信頼します。
- 親の公開鍵は `MAC = HMAC-SHA256(SHA256("mimamori-pairing-v1:"+code), "parentId|signPub|encPub")`
  付きでサーバー経由で届き、端末が MAC 検証できたものだけを信頼します（どちらの向きもサーバーはすり替え不可）。
- 家族の鍵リストは `mimamori-keylist-v1 / version / member=...` の正規形テキストに
  既存の親が署名したもの。端末は「信頼済み親の署名があり版が新しい」リストだけ受理します。
- 端末トークンはペアリング確定時にサーバーが発行し、D1 にはハッシュのみ保存。
  平文は端末が1回受け取るまでだけ `pairings` に残し、受け取り後に消します。

## その他の設計からの変更点

| 項目 | 変更 | 理由 |
|---|---|---|
| 測位 | Fused Location → `LocationManager`（GPS＋Network） | GMS の無いエミュレータ/AOSP でもローカル検証できるため。リース制御（`LiveLocationSession`）は設計書どおり |
| 地図 | Google Maps → OpenStreetMap（osmdroid） | API キー無しでエミュレータ検証できるため |
| 子ども targetSdk | 28（設計書推奨を維持）。compileSdk は 35 | 実機は Android 9。保護者は targetSdk 35 |
| 通信スタック | Gradle 8.11 / AGP 8.7 / Kotlin 2.0、画面はコード生成 View | compileSdk 37 前提の AGP 9 を API 28 端末向けに使う不確実さを避けた |
| 親ログイン画面 | Google の Credential Manager 取得部分は未接続（ID トークン入力欄と検証APIは実装済み） | Firebase/Google プロジェクトが未確定のため。ローカルは開発ログインで代替 |

## サーバーから見える情報

誰がいつ誰に掛けたか（calls のメタデータ）、電池・モード・最終接続、接続元 IP のみ。
SDP・設定・位置・メンテナンス要求の中身はすべて不透明な封緘文字列として中継・保管され、
`sealed_offer` は通話終了時に消えます。プッシュの中身は種別と callId 等の最小限です。

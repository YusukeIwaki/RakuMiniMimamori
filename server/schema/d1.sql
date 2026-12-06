-- D1: family をまたぐ索引だけを持つ (設計書 6章)。
-- family 内のデータは FamilyHub (Durable Object) の SQLite に置く。

-- 親アカウント (OIDC subject -> parent_id)。公開鍵はここにも索引用に置くが、
-- 信頼の根拠はペアリング時の指紋/MAC と署名済み鍵リストであり、この表ではない。
CREATE TABLE IF NOT EXISTS parents (
  oidc_sub  TEXT PRIMARY KEY,
  parent_id TEXT NOT NULL UNIQUE,
  name      TEXT NOT NULL,
  sign_pub  TEXT NOT NULL,
  enc_pub   TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS parent_index (
  oidc_sub  TEXT NOT NULL,
  parent_id TEXT NOT NULL,
  family_id TEXT NOT NULL,
  PRIMARY KEY (parent_id, family_id)
);

CREATE TABLE IF NOT EXISTS device_index (
  token_hash TEXT PRIMARY KEY,
  device_id  TEXT NOT NULL,
  family_id  TEXT NOT NULL
);

-- ペアリング中の一時データ。device_token_plain は子ども端末が受け取るまでだけ
-- 保持し、受け取り後に消す (token 本体は device_index にはハッシュのみ保存)。
CREATE TABLE IF NOT EXISTS pairings (
  code              TEXT PRIMARY KEY,
  device_id         TEXT NOT NULL,
  device_name       TEXT NOT NULL,
  device_sign_pub   TEXT NOT NULL,
  device_enc_pub    TEXT NOT NULL,
  expires_at        INTEGER NOT NULL,
  claimed_family_id TEXT,
  claimed_parent_id TEXT,
  parent_pubs_json  TEXT,
  device_token_plain TEXT
);

CREATE TABLE IF NOT EXISTS invites (
  code       TEXT PRIMARY KEY,
  family_id  TEXT NOT NULL,
  created_by TEXT NOT NULL,
  expires_at INTEGER NOT NULL
);

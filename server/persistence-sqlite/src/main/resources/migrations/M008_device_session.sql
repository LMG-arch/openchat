-- M008 · DeviceSession（规格 11 / FR-ACC-001 / 017：账号 ID、设备 ID、访问 / 刷新令牌哈希、过期、撤销状态）
-- 多设备可并存（无唯一约束）；可单独撤销（FR-ACC-017 平台可分别禁用某台设备会话）。
-- 令牌只存哈希（附录 F / H23：令牌本体绝不入仓入库）；撤销用 revoked_at 时间戳表示（NULL = 有效）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE device_session;，会话历史随之丢失。

CREATE TABLE device_session (
    session_id         TEXT    PRIMARY KEY
        CHECK (session_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    account_id         TEXT    NOT NULL
        REFERENCES account (account_id),
    device_id          TEXT    NOT NULL CHECK (length(device_id) > 0),
    access_token_hash  TEXT    NOT NULL CHECK (length(access_token_hash) > 0),
    refresh_token_hash TEXT    NOT NULL CHECK (length(refresh_token_hash) > 0),
    expires_at         TEXT    NOT NULL CHECK (expires_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    revoked_at         TEXT    CHECK (revoked_at IS NULL OR revoked_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at         TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at         TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version        INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

CREATE INDEX idx_device_session_account ON device_session (account_id);

-- M013 · RegistrationInvite（规格 10.12 自助注册风控 / FR-ACC-011 / CFG-26 / T-P1-04）
-- 邀请码生命周期登记：签发、使用计数、过期、吊销。OCH-2005 判据的三种无效形态
-- （不存在 / 过期 / 已用尽）分别对应本表缺失、expires_at 越界、used_count 达到 max_uses。
-- 邀请码明文不入库（H23 同口径）：只存 SHA-256 摘要，明文只在签发响应出现一次。
-- max_uses 支持一份邀请码供多个 Agent 使用（部署者签发时决定）；used_count 原子递增，
-- 并发消费由 UPDATE ... WHERE used_count < max_uses 的受影响行数判定，不读后写。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE registration_invite;，已签发邀请随之失效
--   （已注册账号不受影响）。

CREATE TABLE registration_invite (
    invite_id   TEXT    PRIMARY KEY
        CHECK (invite_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    method      TEXT    NOT NULL CHECK (method IN ('invite_code')),
    code_digest TEXT    NOT NULL UNIQUE CHECK (length(code_digest) > 0),
    max_uses    INTEGER NOT NULL CHECK (max_uses >= 1),
    used_count  INTEGER NOT NULL DEFAULT 0 CHECK (used_count >= 0 AND used_count <= max_uses),
    expires_at  TEXT    NOT NULL CHECK (expires_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    revoked_at  TEXT    CHECK (revoked_at IS NULL OR revoked_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at  TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at  TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

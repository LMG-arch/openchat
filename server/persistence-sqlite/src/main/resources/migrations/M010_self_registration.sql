-- M010 · SelfRegistration（规格 11 / FR-ACC-011：注册 ID、来源标识、邀请 / 验证信息摘要、账号 ID、时间、结果）
-- 自助注册风控与审计依据，可由管理员整体关闭（CFG-25 / H08）；双通道共用创建服务（FR-ACC-005）。
-- 邀请 / 验证信息只存摘要（脱敏存储，附录 F），不存原文；失败注册的 account_id 为空。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE self_registration;，注册审计随之丢失。

CREATE TABLE self_registration (
    registration_id   TEXT    PRIMARY KEY
        CHECK (registration_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    source_identifier TEXT    NOT NULL CHECK (length(source_identifier) > 0),
    invite_digest     TEXT    NOT NULL CHECK (length(invite_digest) > 0),
    account_id        TEXT
        REFERENCES account (account_id),
    result            TEXT    NOT NULL CHECK (result IN ('accepted', 'rejected')),
    occurred_at       TEXT    NOT NULL CHECK (occurred_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

CREATE INDEX idx_self_registration_source_time ON self_registration (source_identifier, occurred_at);

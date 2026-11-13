-- M006 · AccountProfile（规格 11：账号 ID、昵称 / 名称、头像媒体 ID、签名、简介、版本）
-- 与 account 一对一；仅账号自身可改，每次变更记录 source（FR-ACC-013 / 附录 F）。
-- version 随每次资料变更单调递增，供客户端一致性判断；row_version 为并发控制。
-- 头像引用受控媒体 ID（FR-ACC-003：媒体进受控存储，不存客户端本地路径）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE account_profile;，资料历史随之丢失。

CREATE TABLE account_profile (
    account_id      TEXT    PRIMARY KEY
        REFERENCES account (account_id),
    display_name    TEXT    NOT NULL CHECK (length(display_name) > 0),
    avatar_media_id TEXT
        CHECK (avatar_media_id IS NULL
            OR avatar_media_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    signature       TEXT,
    bio             TEXT,
    profile_version INTEGER NOT NULL DEFAULT 1 CHECK (profile_version >= 1),
    source          TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id   TEXT,
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

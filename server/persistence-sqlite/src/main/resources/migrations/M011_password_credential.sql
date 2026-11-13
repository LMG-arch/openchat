-- M011 · PasswordCredential（规格 11 / FR-ACC-001：真人账号用户名密码凭据，一账号一份）
-- 密码只存强 KDF 哈希与随机盐（规格 9.5 / H23：口令本体与盐值分离存储；CFG-06 参数显式配置，
-- 参数以 JSON 存入 hash_params 列用于校验与渐进升级）。username 服务器实例内唯一（FR-ACC-008：
-- 本地账号标识包含服务器来源，跨服务器同名由「服务器 ID + username」区分，本表唯一性只管本实例）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE password_credential;，密码凭据随之丢失，
--   真人账号需走密码重置流程重建（找回机制另行实现，不在本批次范围）。

CREATE TABLE password_credential (
    account_id    TEXT    PRIMARY KEY
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]')
        REFERENCES account (account_id),
    username      TEXT    NOT NULL UNIQUE CHECK (length(username) > 0),
    password_hash TEXT    NOT NULL CHECK (length(password_hash) > 0),
    password_salt TEXT    NOT NULL CHECK (length(password_salt) > 0),
    hash_params   TEXT    NOT NULL CHECK (json_valid(hash_params) AND json_type(hash_params) = 'object'),
    created_at    TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at    TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version   INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

CREATE UNIQUE INDEX idx_password_credential_username ON password_credential (username);

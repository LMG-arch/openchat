-- M009 · AgentCredential（规格 11 / FR-ACC-012：凭证 ID、绑定账号 ID、权限集合、来源标注、过期与吊销状态）
-- 一凭证只绑一账号；一账号可多凭证（同账号多凭证可查，越权凭证查询返回权限错误）。
-- 只存哈希（附录 F / H23）；权限集合为契约登记权限名清单的 JSON 数组，不含管理员能力（H05 / H08）。
-- 吊销（revoked_at）即断 WebSocket、停 Webhook、拒绝新写（H07）；轮换由凭证模块（T-P1-03）实现。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE agent_credential;，凭证历史随之丢失。

CREATE TABLE agent_credential (
    credential_id  TEXT    PRIMARY KEY
        CHECK (credential_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    account_id     TEXT    NOT NULL
        REFERENCES account (account_id),
    permission_set TEXT    NOT NULL CHECK (json_valid(permission_set) AND json_type(permission_set) = 'array'),
    source         TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    token_hash     TEXT    NOT NULL UNIQUE CHECK (length(token_hash) > 0),
    expires_at     TEXT    CHECK (expires_at IS NULL OR expires_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    revoked_at     TEXT    CHECK (revoked_at IS NULL OR revoked_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at     TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at     TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version    INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

CREATE INDEX idx_agent_credential_account ON agent_credential (account_id);

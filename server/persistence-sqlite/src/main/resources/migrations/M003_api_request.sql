-- M003 · ApiRequest（计划书 5.2 / 规格 11：请求 ID、账号 ID、凭证 ID、source、接口、结果、时间）
-- 请求审计与幂等依据：敏感参数必须脱敏后摘要存储（附录 F），不保存明文正文或凭证。
-- 幂等：记 idempotency_key 与凭证的关联索引；幂等命中冲突判定在 M014 批次的幂等记录表中实现。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE api_request;，请求审计历史随之丢失。

CREATE TABLE api_request (
    request_id              TEXT    PRIMARY KEY
        CHECK (request_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    account_id              TEXT,   -- 匿名可读接口（如 /api/server/v1）允许为空
    credential_id           TEXT,
    source                  TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    endpoint                TEXT    NOT NULL CHECK (length(endpoint) > 0),  -- 方法 + 路径模板
    result                  TEXT    NOT NULL CHECK (length(result) > 0),    -- 'ok' 或 OCH- 错误码
    idempotency_key         TEXT,
    request_params_redacted TEXT    NOT NULL CHECK (length(request_params_redacted) > 0),
    occurred_at             TEXT    NOT NULL CHECK (occurred_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at              TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at              TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version             INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

CREATE INDEX idx_api_request_account_time ON api_request (account_id, occurred_at);
CREATE INDEX idx_api_request_credential_idempotency ON api_request (credential_id, idempotency_key);

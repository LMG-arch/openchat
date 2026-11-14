-- M018 · 写基础设施（计划书 4.2 标准写操作序列 / T-P1-08：审计日志、幂等框架、服务端序号）
-- WriteIdempotency（手册 2.7 / 5.1「幂等记录必须独立存储」）：按「凭证 ID + 幂等键」保存首次
--   业务结果与首次 meta，保留期由 OCH_IDEMPOTENCY_RESULT_TTL_SECONDS（CFG-41）决定；
--   参数指纹（规范化请求参数的 sha256）用于幂等命中与参数冲突（OCH-4001）判定；
--   过期行由读取方惰性清除，禁止「永久保留」兜底（CFG-41）。
-- ServerSequence（计划书 4.1：服务端单调递增 64 位序号，用于消息顺序、并发冲突判定与事件游标）：
--   全局单行计数器，在写事务内分配；消息 / 事件批次落库后复用同一事实源。
-- api_request 追加列（手册 2.13 审计字段补全）：server_seq（写操作的服务端序号，读请求为空）、
--   client（X-Openchat-Client 客户端标识）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE write_idempotency; DROP TABLE server_sequence;
--   并按 SQLite 重建流程移除 api_request 两列，幂等结果与序号计数随之丢失（审计主行保留）。

CREATE TABLE write_idempotency (
    caller_scope       TEXT    NOT NULL,  -- 凭证 ID / 设备会话 ID（手册 2.7：凭证 ID + 幂等键）
    idempotency_key    TEXT    NOT NULL CHECK (length(idempotency_key) > 0),
    account_id         TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    endpoint           TEXT    NOT NULL CHECK (length(endpoint) > 0),
    request_fingerprint TEXT   NOT NULL CHECK (length(request_fingerprint) = 64),  -- sha256 hex
    result_json        TEXT    NOT NULL CHECK (length(result_json) > 0),
    meta_json          TEXT    NOT NULL CHECK (length(meta_json) > 0),
    created_at         TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    expires_at         TEXT    NOT NULL CHECK (expires_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at         TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version        INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    PRIMARY KEY (caller_scope, idempotency_key)
);

CREATE INDEX idx_write_idempotency_expiry ON write_idempotency (expires_at);

CREATE TABLE server_sequence (
    seq_name     TEXT    PRIMARY KEY CHECK (seq_name = 'global'),
    current_value INTEGER NOT NULL CHECK (current_value >= 0),
    updated_at   TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version  INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

ALTER TABLE api_request ADD COLUMN server_seq INTEGER;
ALTER TABLE api_request ADD COLUMN client TEXT;

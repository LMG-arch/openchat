-- M016 · RelationRequest（规格 11 / FR-CON-007 / 008 / T-P1-05，计划书 5.2 Relation 批次）
-- 好友申请：申请 ID、发起账号、接收账号、状态、附言、幂等 ID、时间。
-- 接受、拒绝、取消、过期互斥（规格 11：单状态列判定）；幂等 ID 全局唯一（FR-CON-007）。
-- 同一双方（无序对）最多一条 pending 申请（部分唯一索引，OCH-4005 数据库底线）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE relation_request;，申请历史随之丢失。

CREATE TABLE relation_request (
    request_id           TEXT    PRIMARY KEY
        CHECK (request_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    requester_account_id TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (requester_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    recipient_account_id TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (recipient_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    status               TEXT    NOT NULL CHECK (status IN ('pending', 'accepted', 'rejected', 'cancelled', 'expired')),
    message              TEXT    CHECK (message IS NULL OR length(message) > 0),
    idempotency_key      TEXT    NOT NULL UNIQUE CHECK (length(idempotency_key) > 0),
    resolved_at          TEXT    CHECK (resolved_at IS NULL OR resolved_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at           TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at           TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version          INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    CHECK (requester_account_id != recipient_account_id),
    CHECK (status = 'pending' OR resolved_at IS NOT NULL)
);

-- 同一双方无序对最多一条未完结申请（canonical a<b，OCH-4005 底线）。
CREATE UNIQUE INDEX idx_relation_request_pending_pair ON relation_request (
    CASE WHEN requester_account_id < recipient_account_id THEN requester_account_id ELSE recipient_account_id END,
    CASE WHEN requester_account_id < recipient_account_id THEN recipient_account_id ELSE requester_account_id END
) WHERE status = 'pending';
CREATE INDEX idx_relation_request_recipient ON relation_request (recipient_account_id, status);
CREATE INDEX idx_relation_request_requester ON relation_request (requester_account_id, status);

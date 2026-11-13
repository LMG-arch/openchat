-- M001 · ServerIdentity（计划书 5.2 M001—M004 批次 / 规格 11 数据模型 / CFG-03）
-- 稳定服务器身份：身份不随域名或中继地址变化（H13 / 10.6）。
-- 回滚说明（R30）：已发布迁移不可修改；如需回滚，只能由新迁移执行
--   DROP TABLE server_identity;  并接受所有已派生身份信息失效的后果。
-- 时间统一 RFC 3339 UTC 毫秒精度（手册 2.9 / R28）；ID 统一 UUID v7（手册 2.9）。
-- 单行约束：一个实例只有一个稳定身份；server_id 为 UUID v7 且唯一。

CREATE TABLE server_identity (
    id                  INTEGER PRIMARY KEY CHECK (id = 1),
    server_id           TEXT    NOT NULL UNIQUE
        CHECK (server_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    identity_public_key TEXT    NOT NULL CHECK (length(identity_public_key) > 0),
    cert_fingerprint    TEXT    NOT NULL CHECK (length(cert_fingerprint) > 0),
    status              TEXT    NOT NULL CHECK (status IN ('active', 'retired')),
    created_at          TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at          TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version         INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

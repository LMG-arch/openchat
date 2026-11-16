-- M037 · relation_request 幂等键唯一性收窄到发起人作用域（D-A-212 / KI-016）
--
-- 缺陷：M016 第 21 行把 idempotency_key 写成**表级全局唯一**
--   （`idempotency_key TEXT NOT NULL UNIQUE`，不区分发起人），而
--   `RelationRequestService.send` 用 `byIdempotencyKey(key)` **全局查**后仅比较
--   `requesterAccountId`，不同即抛 409。后果：**A 用一个幂等键发起申请后，
--   B 用同一个键发起申请会被 409 拒绝**，而 B 从未发起过任何申请。
--   幂等键是客户端自选的 `X-Openchat-Idempotency-Key`（按请求体摘要派生很常见），
--   两个不同账号对同一目标发同样的文字时，第二个人的申请永久失败；恶意账号还可
--   预先占用常见键值，阻断他人的加好友路径 → 跨账号互相顶掉。
--   与 D-A-210（push_token）、D-A-211（report）同族：**唯一约束的作用域比业务语义宽**。
--
-- 修正口径：幂等的正确作用域是「**同一调用者的同一操作**」（与 write_idempotency 按
--   账号隔离同口径），不是「全库同一字符串」。唯一性收窄为
--   `(requester_account_id, idempotency_key)`：
--     - 同一发起人的同一键仍严格幂等（重放返回原行，不新增）；
--     - 不同发起人的同键互不干扰（各自独立成功）。
--
-- 为什么必须重建表：M016 的 `UNIQUE` 是**内联列约束**，SQLite 为其建的是
--   `sqlite_autoindex_relation_request_2` 隐式索引，**无法 DROP INDEX**；只能按官方
--   12 步表重建流程（M026 / M028 先例）：PRAGMA legacy_alter_table=ON + RENAME →
--   CREATE → INSERT → DROP。legacy 模式不改写子表 REFERENCES 子句。
--
-- 回滚说明（R30）：如需回滚，先删除各发起人名下重复的 (requester, key) 行（本迁移允许
--   出现的唯一新形态），再按 M016 原口径重建表（恢复全局 UNIQUE）。

PRAGMA legacy_alter_table=ON;

ALTER TABLE relation_request RENAME TO relation_request_pre_m037;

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
    -- D-A-212：不再内联 UNIQUE；唯一性在下方按 (requester, key) 建复合唯一索引
    idempotency_key      TEXT    NOT NULL CHECK (length(idempotency_key) > 0),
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

INSERT INTO relation_request (
    request_id, requester_account_id, recipient_account_id, status, message,
    idempotency_key, resolved_at, created_at, updated_at, row_version)
SELECT
    request_id, requester_account_id, recipient_account_id, status, message,
    idempotency_key, resolved_at, created_at, updated_at, row_version
FROM relation_request_pre_m037;

DROP TABLE relation_request_pre_m037;

-- 幂等作用域 = 同一发起人（D-A-212）：同一账号同键严格幂等，跨账号同键互不干扰
CREATE UNIQUE INDEX idx_relation_request_requester_idempotency
    ON relation_request (requester_account_id, idempotency_key);

-- 同一双方无序对最多一条未完结申请（canonical a<b，OCH-4005 底线）——M016 原口径保留
CREATE UNIQUE INDEX idx_relation_request_pending_pair ON relation_request (
    CASE WHEN requester_account_id < recipient_account_id THEN requester_account_id ELSE recipient_account_id END,
    CASE WHEN requester_account_id < recipient_account_id THEN recipient_account_id ELSE requester_account_id END
) WHERE status = 'pending';
CREATE INDEX idx_relation_request_recipient ON relation_request (recipient_account_id, status);
CREATE INDEX idx_relation_request_requester ON relation_request (requester_account_id, status);

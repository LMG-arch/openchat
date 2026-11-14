-- M019 · Conversation（direct）（FR-MSG-020 / 012 / 计划书 5.2 会话与消息批次 / T-P2-01）
-- 一对一会话行：同一双方唯一（无序对规范化 account_a_id < account_b_id + 唯一索引），
-- 真人↔真人、真人↔AI、AI↔AI 共用同一张表与同一领域服务，不含主体类型字段
-- （FR-CON-006 同口径：actor_type 不进入会话模型）。
-- type 仅允许 'direct'：群会话随 T-P6-01 以新增迁移扩展枚举并引入群成员授权表
-- （附录 F：群成员资格是独立授权表），不在本迁移预留无授权表的半成品状态。
-- FR-MSG-012：发起会话要求双方已建立关系且互不屏蔽（守卫在领域层，
-- 唯一事实源为 relation / relation_block 表，本表不复制状态）。
-- last_seq / last_message_at：最近一条消息的服务端序号与时间（与消息写入同事务刷新，
-- 供会话列表排序与最近消息摘要 FR-MSG-010；无消息时为 NULL）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE message; DROP TABLE conversation;，
-- 会话与消息历史随之丢失。

CREATE TABLE conversation (
    conversation_id TEXT    PRIMARY KEY
        CHECK (conversation_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    type            TEXT    NOT NULL CHECK (type IN ('direct')),
    account_a_id    TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_a_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    account_b_id    TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_b_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    created_by      TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (created_by GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    last_seq        INTEGER CHECK (last_seq IS NULL OR last_seq >= 1),
    last_message_at TEXT    CHECK (last_message_at IS NULL OR last_message_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    CHECK (account_a_id < account_b_id),
    CHECK (created_by = account_a_id OR created_by = account_b_id),
    CHECK ((last_seq IS NULL AND last_message_at IS NULL) OR (last_seq IS NOT NULL AND last_message_at IS NOT NULL))
);

CREATE UNIQUE INDEX idx_conversation_direct_pair ON conversation (account_a_id, account_b_id);
CREATE INDEX idx_conversation_a ON conversation (account_a_id, type, last_seq);
CREATE INDEX idx_conversation_b ON conversation (account_b_id, type, last_seq);

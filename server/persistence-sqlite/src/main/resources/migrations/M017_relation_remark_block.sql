-- M017 · AccountRemark + RelationBlock（计划书 5.2 Relation 批次：本地备注 / 屏蔽关系）
-- AccountRemark（FR-PRO-009）：其他账号对公开资料只能设置不影响他人的本地备注；
-- 备注按（owner, target）私有，owner 之外任何账号不可读写（API 层按 OCH-3001 鉴权）。
-- RelationBlock（FR-GOV-004 / FR-CON-009）：方向性屏蔽，blocker 阻止 blocked 的一切新交互
-- （私聊、群内新消息展示、动态可见、主动行为）；双向屏蔽是两行；屏蔽不删除关系行，
-- 解除屏蔽恢复到屏蔽前状态（关系行 status 不变）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE account_remark; DROP TABLE relation_block;，
--   备注与屏蔽状态随之丢失（关系行不受影响）。

CREATE TABLE account_remark (
    owner_account_id  TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (owner_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    target_account_id TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (target_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    remark            TEXT    NOT NULL CHECK (length(remark) > 0),
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    CHECK (owner_account_id != target_account_id),
    PRIMARY KEY (owner_account_id, target_account_id)
);

CREATE TABLE relation_block (
    blocker_account_id  TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (blocker_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    blocked_account_id  TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (blocked_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    created_at          TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at          TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version         INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    CHECK (blocker_account_id != blocked_account_id),
    PRIMARY KEY (blocker_account_id, blocked_account_id)
);

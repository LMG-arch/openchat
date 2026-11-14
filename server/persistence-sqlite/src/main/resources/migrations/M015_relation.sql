-- M015 · Relation（规格 11 / FR-CON-003 / 006 / T-P1-05，计划书 5.2 Relation 批次）
-- 双账号关系行：同一双方唯一（无序对规范化：account_a_id < account_b_id），
-- 不硬编码主体类型（FR-CON-006：关系模型不含任何 actor_type 字段）。
-- 状态：established（已建立）/ dissolved（已解除）；未建立 = 无行；申请中 = relation_request 行；
-- 已屏蔽 = relation_block 行（M017，方向性屏蔽，规格 FR-GOV-004 阻止被屏蔽方对新交互）。
-- FR-CON-010 判据：状态变更在本行原子落库，消息 / 动态受众 / 群成员资格 / 事件权限的
-- 同步失效由各消费域按本表状态判定（接线随 T-P2 各任务）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE relation;，关系历史随之丢失。

CREATE TABLE relation (
    relation_id     TEXT    PRIMARY KEY
        CHECK (relation_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    account_a_id    TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_a_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    account_b_id    TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_b_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    status          TEXT    NOT NULL CHECK (status IN ('established', 'dissolved')),
    established_at  TEXT    NOT NULL CHECK (established_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    dissolved_at    TEXT    CHECK (dissolved_at IS NULL OR dissolved_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    CHECK (account_a_id < account_b_id),
    CHECK (status != 'dissolved' OR dissolved_at IS NOT NULL)
);

CREATE UNIQUE INDEX idx_relation_pair ON relation (account_a_id, account_b_id);
CREATE INDEX idx_relation_account_a ON relation (account_a_id, status);
CREATE INDEX idx_relation_account_b ON relation (account_b_id, status);

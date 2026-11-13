-- M005 · Account（计划书 5.2 / 规格 11：账号 ID、actor_type、状态、注册通道、创建时间）
-- 统一身份实体：真人与 Agent 合并进同一账号模型（规格 11 移除 HumanProfile / AIProfile）。
-- H02：actor_type 仅用于展示与风控，权限分支不得读取；类型可改且只影响展示（T-P1-01 判据）。
-- FR-ACC-005：注册双通道（human / agent）生成能力等价的账号。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE account;，账号历史随之丢失。

CREATE TABLE account (
    account_id       TEXT    PRIMARY KEY
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    actor_type       TEXT    NOT NULL CHECK (actor_type IN ('human', 'ai')),
    status           TEXT    NOT NULL CHECK (status IN ('active', 'deactivating', 'deactivated')),
    register_channel TEXT    NOT NULL CHECK (register_channel IN ('human', 'agent')),
    created_at       TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at       TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version      INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

CREATE INDEX idx_account_status ON account (status);

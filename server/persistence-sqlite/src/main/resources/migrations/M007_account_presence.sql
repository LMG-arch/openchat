-- M007 · AccountPresence（规格 11 / FR-ACC-015：账号 ID、在线 / 离线 / 隐身 / 注销中状态、来源、更新时间）
-- 与 account 一对一；状态变更不删除业务数据（资料、关系、历史消息全部保留）。
-- 离线 / 隐身仅改变可见状态与推送行为；注销中（deactivating）与 account.status 联动由注销模块维护。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE account_presence;，在线状态随之丢失。

CREATE TABLE account_presence (
    account_id     TEXT    PRIMARY KEY
        REFERENCES account (account_id),
    presence_state TEXT    NOT NULL CHECK (presence_state IN ('online', 'offline', 'invisible', 'deactivating')),
    source         TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id  TEXT,
    created_at     TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at     TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version    INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

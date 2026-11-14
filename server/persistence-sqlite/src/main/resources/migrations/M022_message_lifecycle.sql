-- M022 · MessageLifecycle（FR-MSG-013 / 014 / 016 / 017 / 计划书 7.3 T-P2-03）
-- 消息生命周期独立标记：撤回与仅自己删除是两个语义、两个接口（H19），均独立存储、
-- 不覆盖原记录（附录 F：撤回、删除标记……独立存储，不靠覆盖原记录实现）。
-- message_recall：撤回标记（FR-MSG-013，发送者本人在 CFG-38 窗口内，对双方生效）。
--   recalled_by 必须是原消息发送者（服务端守卫，领域层校验）；server_seq 为本标记的
--   全局写入序号（M018 server_sequence，与业务写同事务分配），用作 /sync 游标锚点；
--   source / credential_id 写留痕（FR-MSG-025 同口径）。
-- message_tombstone：仅自己删除标记 MessageTombstone（FR-MSG-014，只影响本账号自己的
--   视图，不影响对方）；按（消息, 账号）一行；delete_type 首版仅登记 self_view，
--   其他删除语义随对应任务 additive 扩展枚举，不预留半成品值。
-- message 表追加引用 / 转发来源列（FR-MSG-016 / 017，附录 F Message 模型「引用来源、
--   转发来源」）：quoted_message_id 引用原消息；quote_summary 发送时原消息正文快照
--   （降级展示按读者计算，不回写本列）；forward_from_message_id 转发来源。二者互斥、
--   不可同时在场，且引用必须带快照。撤回状态不进本表 status 列——status 保持受理
--   语义（'sent'），撤回经 message_recall 标记在读取时合成，满足「不覆盖原记录」。
-- 回滚说明（R30）：如需回滚，由新迁移 DROP TABLE message_recall / message_tombstone
--   并 ALTER TABLE message DROP COLUMN 三列（SQLite 3.35+ 支持）；消息原文始终在
--   message 表不受影响。

CREATE TABLE message_recall (
    message_id    TEXT    NOT NULL
        REFERENCES message (message_id),
    recalled_by   TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (recalled_by GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    server_seq    INTEGER NOT NULL UNIQUE CHECK (server_seq >= 1),
    source        TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id TEXT,
    recalled_at   TEXT    NOT NULL CHECK (recalled_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    PRIMARY KEY (message_id)
);

CREATE INDEX idx_message_recall_account_seq ON message_recall (recalled_by, server_seq);

CREATE TABLE message_tombstone (
    message_id    TEXT    NOT NULL
        REFERENCES message (message_id),
    account_id    TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    delete_type   TEXT    NOT NULL CHECK (delete_type IN ('self_view')),
    server_seq    INTEGER NOT NULL CHECK (server_seq >= 1),
    source        TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id TEXT,
    deleted_at    TEXT    NOT NULL CHECK (deleted_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    PRIMARY KEY (message_id, account_id)
);

CREATE INDEX idx_message_tombstone_account_seq ON message_tombstone (account_id, server_seq);

ALTER TABLE message ADD COLUMN quoted_message_id TEXT
    REFERENCES message (message_id);
ALTER TABLE message ADD COLUMN quote_summary TEXT
    CHECK (quote_summary IS NULL OR (length(quote_summary) >= 1 AND length(quote_summary) <= 4000));
ALTER TABLE message ADD COLUMN forward_from_message_id TEXT
    REFERENCES message (message_id);
-- 表级互斥（引用与转发不得并用、引用必须带快照）无法经 ALTER TABLE 补 CHECK 约束，
-- 由领域层 MessageService.sendText 写入前守卫（见 decisions-auto T-P2-03）。

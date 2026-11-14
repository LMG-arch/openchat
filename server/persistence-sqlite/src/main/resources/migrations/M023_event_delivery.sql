-- M023 · Event / EventDelivery / AgentSubscription（附录 D / 计划书 7.3 T-P2-05）
-- event：不可变事件行（附录 D 信封字段全集；每接收账号一行）。server_seq 为产生该
--   事件的标准写自身在 M018 分配的全局序号（D-A-044：事件游标与业务写同一全局序号，
--   不另立第二套序号、不二次分配）；同一写的多个接收账号行共享同一 server_seq，
--   唯一索引 (server_seq, recipient_account_id) 守卫「每接收账号每写至多一个事件」。
--   不可变性由触发器强制：任何 UPDATE / DELETE 直接 ABORT（附录 F「事件投递……独立
--   存储，不靠覆盖原记录实现」；不可变是 schema 级保证而非纪律约定）。
--   signature 为「签名或投递凭证」占位（附录 D 信封字段），Webhook 签名随 T-P2-06
--   填充；本层写空串，不发明未登记签名机制。
-- agent_subscription：订阅绑定账号（附录 F），接入方式首版登记 webhook / websocket
--   两通道（T-P2-06 / 07 分别投递），event_types 为过滤清单 JSON 数组（空数组 = 全部
--   登记类型），状态 active / paused / removed（removed 终态，订阅配置变更可审计）。
-- event_delivery：按（事件, 订阅）一行 PK，重复投递不产生新业务副作用（附录 D
--   EventDelivery 判据）；status 沿用附录 E Webhook 投递状态机全序登记，投递推进
--   随 T-P2-06 / 07，本层只写 pending 初态。
-- 回滚说明（R30）：如需回滚，由新迁移 DROP TABLE event_delivery / agent_subscription /
--   event 并 DROP TRIGGER 三个守护触发器。

CREATE TABLE agent_subscription (
    subscription_id TEXT    NOT NULL PRIMARY KEY,
    account_id      TEXT    NOT NULL
        REFERENCES account (account_id),
    channel         TEXT    NOT NULL CHECK (channel IN ('webhook', 'websocket')),
    target_config   TEXT    NOT NULL CHECK (json_valid(target_config) AND json_type(target_config) = 'object'),
    event_types     TEXT    CHECK (event_types IS NULL OR (json_valid(event_types) AND json_type(event_types) = 'array')),
    version         INTEGER NOT NULL CHECK (version >= 1),
    status          TEXT    NOT NULL CHECK (status IN ('active', 'paused', 'removed')),
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL CHECK (row_version >= 0)
);

CREATE INDEX idx_agent_subscription_account ON agent_subscription (account_id, status);

CREATE TABLE event (
    event_id           TEXT    NOT NULL PRIMARY KEY,
    event_type         TEXT    NOT NULL,
    event_version      INTEGER NOT NULL CHECK (event_version >= 1),
    server_id          TEXT    NOT NULL,
    occurred_at        TEXT    NOT NULL CHECK (occurred_at GLOB
        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    server_seq         INTEGER NOT NULL CHECK (server_seq >= 1),
    recipient_account_id TEXT  NOT NULL
        REFERENCES account (account_id),
    actor_account_id   TEXT    NOT NULL
        REFERENCES account (account_id),
    source             TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    resource_type      TEXT    NOT NULL,
    resource_id        TEXT    NOT NULL,
    signature          TEXT    NOT NULL CHECK (length(signature) <= 4096),
    trace_id           TEXT    NOT NULL,
    payload            TEXT    CHECK (payload IS NULL OR json_valid(payload))
);

CREATE INDEX idx_event_recipient_seq ON event (recipient_account_id, server_seq);
CREATE INDEX idx_event_resource ON event (resource_type, resource_id);

-- 每接收账号每写至多一个事件（D-A-044）：同一写的接收账号行共享 server_seq，
-- 跨写单调；该守卫同时防止同一写对同一接收账号重复发射。
CREATE UNIQUE INDEX uq_event_write_recipient ON event (server_seq, recipient_account_id);

CREATE TABLE event_delivery (
    event_id       TEXT    NOT NULL
        REFERENCES event (event_id),
    subscription_id TEXT   NOT NULL
        REFERENCES agent_subscription (subscription_id),
    status         TEXT    NOT NULL CHECK (status IN
        ('pending', 'delivering', 'confirmed', 'retrying', 'dead', 'requeued')),
    attempts       INTEGER NOT NULL CHECK (attempts >= 0),
    next_retry_at  TEXT    CHECK (next_retry_at IS NULL OR next_retry_at GLOB
        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    error          TEXT,
    created_at     TEXT    NOT NULL CHECK (created_at GLOB
        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at     TEXT    NOT NULL CHECK (updated_at GLOB
        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    PRIMARY KEY (event_id, subscription_id)
);

CREATE INDEX idx_event_delivery_subscription ON event_delivery (subscription_id, status);

-- 事件不可变（附录 D / 附录 F）：事件行一经写入不得更新或删除；修正历史的唯一
-- 途径是后续业务写产生新事件（序号单调），绝不覆盖旧行。
CREATE TRIGGER trg_event_no_update BEFORE UPDATE ON event
BEGIN
    SELECT RAISE(ABORT, 'event rows are immutable (appendix D / appendix F)');
END;

CREATE TRIGGER trg_event_no_delete BEFORE DELETE ON event
BEGIN
    SELECT RAISE(ABORT, 'event rows are immutable (appendix D / appendix F)');
END;

-- M021 · MessageReadPosition（FR-MSG-019 / 计划书 7.3 T-P2-02）
-- 已读位置（FR-MSG-019：多设备必须同步消息、撤回、删除标记和已读位置，通过服务端游标
-- 和设备会话恢复，不得只在单台设备本地修改）：按（会话, 账号）一行存储，服务端为唯一
-- 事实源——同一账号的全部设备共享同一游标，任一设备推进对所有设备立即生效。
-- last_read_seq：已读到的消息服务端序号；单调不回退（回退值被服务端忽略，FG-08
-- 「不得用客户端时间覆盖服务端序号」），未读数由领域层推导计算（已读位置之后、
-- 非本人发送的消息数，FR-MSG-010），不在本表落库计数避免计数漂移。
-- server_seq：本行最后一次推进时分配的全局写入序号（M018 server_sequence，与业务写
-- 同事务分配），用作多设备同步补拉（GET /api/app/v1/sync）的游标锚点。
-- source / credential_id：写留痕（FR-MSG-025 同口径，由服务端从凭证推导）。
-- 撤回 / 删除标记按附录 F 独立存储，随 T-P2-03 新增迁移，不在本迁移预留半成品状态。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE message_read_position;，
-- 已读位置随之丢失（消息历史不受影响，未读数回到全量）。

CREATE TABLE message_read_position (
    conversation_id TEXT    NOT NULL
        REFERENCES conversation (conversation_id),
    account_id      TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    last_read_seq   INTEGER NOT NULL CHECK (last_read_seq >= 1),
    server_seq      INTEGER NOT NULL CHECK (server_seq >= 1),
    source          TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id   TEXT,
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    PRIMARY KEY (conversation_id, account_id)
);

CREATE INDEX idx_read_position_account_seq ON message_read_position (account_id, server_seq);

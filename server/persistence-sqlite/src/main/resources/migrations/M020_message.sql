-- M020 · Message（FR-MSG-004 / 005 / 025 / 计划书 5.2 会话与消息批次 / T-P2-01）
-- 消息行（FR-MSG-020：一对一会话、AI↔AI 会话与混合群会话共用同一消息表与同一领域服务，
-- 不存在第二套消息逻辑；群会话行随 T-P6-01 进入本表）。
-- server_seq：来自 M018 server_sequence 的全局单调序号（与业务写入同事务分配，
-- 计划书 4.2 第 6 步），用于消息顺序、历史游标与冲突判定（FR-MSG-025：冲突判定按服务端序号）。
-- status 表示服务端受理状态：平台只存储已受理消息；撤回 / 删除标记按附录 F 独立存储
-- （不靠覆盖原记录实现），随 T-P2-03 新增迁移；消息类型 'text' 先行，图片 / 语音
-- 随 P3 媒体任务以新增迁移扩展并引入 MediaAsset 引用校验。
-- source / credential_id：FR-MSG-025 来源标注与凭证留痕（由服务端从凭证推导，不采信客户端自报）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE message;，消息历史随之丢失。

CREATE TABLE message (
    message_id        TEXT    PRIMARY KEY
        CHECK (message_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    conversation_id   TEXT    NOT NULL
        REFERENCES conversation (conversation_id),
    sender_account_id TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (sender_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    type              TEXT    NOT NULL CHECK (type IN ('text')),
    content           TEXT    NOT NULL CHECK (length(TRIM(content)) > 0),
    server_seq        INTEGER NOT NULL CHECK (server_seq >= 1),
    status            TEXT    NOT NULL CHECK (status IN ('sent')),
    source            TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id     TEXT,
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

CREATE UNIQUE INDEX idx_message_server_seq ON message (server_seq);
CREATE INDEX idx_message_conversation_seq ON message (conversation_id, server_seq);
CREATE INDEX idx_message_sender ON message (sender_account_id, conversation_id);

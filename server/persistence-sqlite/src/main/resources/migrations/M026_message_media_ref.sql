-- M026 · MessageMediaRef + message 表类型扩展（FR-MED-004 / 006 / 附录 F「消息与动态的媒体通过
--   MediaAsset ID 和排序位置引用」/ T-P3-05 消息-媒体引用）。
--
-- (1) message 表重建（SQLite 官方表重建流程，lang_altertable procedure）：M020 的
--     type CHECK IN ('text') 与 content 非空白 CHECK 是表级约束，SQLite 无法经 ALTER TABLE
--     修改 CHECK，按官方流程在同一事务内 RENAME → CREATE → 复制 → DROP 完成：
--     - type 扩展登记 image / voice（FR-MED-006 媒体消息；M020 头注「图片 / 语音随 P3
--       媒体任务以新增迁移扩展」的落点）；
--     - 正文约束按类型分化：text 仍拒绝空白正文；image / voice 正文恒为空串（附录 F
--       「不把文件路径写入正文」——媒体经引用段表达，不写正文也不写存储路径）；
--     - 行数据 / 索引 / 自引用与外键全部保留（M022 三列含 REFERENCES message 自引用）。
--     迁移运行器统一在迁移事务内 foreign_keys=OFF、提交前 PRAGMA foreign_key_check
--     全库复核（SqliteDatabase.applyOne；常开 FK 下 DROP 父表会被子表隐式 DELETE 卡住，
--     官方流程即要求事务内关闭）。
-- (2) message_media_ref：消息对 MediaAsset 的引用行——授权派生的唯一事实源（D-A-061
--     预留的引用方登记面）：接收方对媒体的读取授权 = 所有者 OR「引用该媒体的消息所在会话
--     参与者」，每次读取请求实时判定，无独立授权表、无缓存。
--     position：附录 F 要求的排序位置；首版每消息至多一条引用（发送 / 转发路径只写
--     position=0），多图消息随对应任务 additive 扩展（position 已就位，不预留第二套结构）。
--     引用产生路径仅两处（白名单）：发送媒体消息（sendMedia，引用必须 available）与
--     转发媒体消息（服务端复制引用行到新消息，不复制文件，FR-MSG-017）。
--     引用不解除：撤回 / 仅自己删除标记不删除引用行（撤回为独立标记不覆盖原记录，附录 F）；
--     仍被引用的媒体所有者删除被拒（OCH-4008，附录 F「按引用计数清理，不得删仍被引用的
--     文件」）。
--     转写事件接收面：转写终态事件按本表派生接收面（所有者 + 会话参与者，D-A-063）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE message_media_ref;（引用授权随之
--   丢失）并按 M020 / M022 原口径重建 message 表——注意旧口径 CHECK 拒绝 image / voice
--   行，重建前必须先迁移或清理媒体消息行（媒体消息在旧版本无消费路径）。

-- legacy_alter_table=ON：现代 SQLite（3.26+）在 RENAME 时会把子表（message_recall /
-- message_tombstone）的 REFERENCES 子句一并改写到新名，DROP 旧表后子表外键悬空
-- （prepare 即报 no such table: message_pre_m026）。legacy 模式不改写引用子句，子表
-- 外键保持指向 message，重建同名表后外键自然落到新表。
PRAGMA legacy_alter_table=ON;

ALTER TABLE message RENAME TO message_pre_m026;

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
    type              TEXT    NOT NULL CHECK (type IN ('text', 'image', 'voice')),
    content           TEXT    NOT NULL CHECK (
                          (type = 'text' AND length(TRIM(content)) > 0)
                          OR (type IN ('image', 'voice') AND length(content) = 0)
                      ),
    server_seq        INTEGER NOT NULL CHECK (server_seq >= 1),
    status            TEXT    NOT NULL CHECK (status IN ('sent')),
    source            TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id     TEXT,
    -- M022 三列原口径保留：引用与转发互斥、引用必须带快照（表级互斥无法经 CHECK 表达，
    -- 由领域层 MessageService 写入前守卫，decisions-auto T-P2-03 同口径）
    quoted_message_id        TEXT REFERENCES message (message_id),
    quote_summary            TEXT
        CHECK (quote_summary IS NULL OR (length(quote_summary) >= 1 AND length(quote_summary) <= 4000)),
    forward_from_message_id  TEXT REFERENCES message (message_id),
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

-- 索引在 DROP 旧表之后重建：ALTER TABLE RENAME 时旧索引沿用原名留在 message_pre_m026
-- 上，重建前创建同名索引会撞名（官方 lang_altertable 流程即把 CREATE INDEX 排在复制之后）
INSERT INTO message (message_id, conversation_id, sender_account_id, type, content, server_seq,
                     status, source, credential_id, quoted_message_id, quote_summary,
                     forward_from_message_id, created_at, updated_at, row_version)
SELECT message_id, conversation_id, sender_account_id, type, content, server_seq,
       status, source, credential_id, quoted_message_id, quote_summary,
       forward_from_message_id, created_at, updated_at, row_version
FROM message_pre_m026;

DROP TABLE message_pre_m026;

PRAGMA legacy_alter_table=OFF;

CREATE UNIQUE INDEX idx_message_server_seq ON message (server_seq);
CREATE INDEX idx_message_conversation_seq ON message (conversation_id, server_seq);
CREATE INDEX idx_message_sender ON message (sender_account_id, conversation_id);

CREATE TABLE message_media_ref (
    message_id TEXT    NOT NULL
        REFERENCES message (message_id)
        CHECK (message_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    media_id   TEXT    NOT NULL
        REFERENCES media_asset (media_id)
        CHECK (media_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    position   INTEGER NOT NULL CHECK (position >= 0),
    created_at TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    PRIMARY KEY (message_id, position)
);

-- 授权派生与删除守卫的主扫描键：按 media_id 找引用（接收方鉴权 / 删除拒绝 / 转写接收面）
CREATE INDEX idx_message_media_ref_media ON message_media_ref (media_id);

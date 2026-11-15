-- M028 · Group 批次（一）：conversation.type 扩展 group + group_conversation（群资料与状态）
--   （FR-GRP-001 / 003 / 008 / FR-MSG-020 / H09 / 计划书 5.2 M028—M031 / T-P6-01）
--
-- (1) conversation 表重建（SQLite 官方表重建流程 lang_altertable）：M019 的
--     `type CHECK (type IN ('direct'))`、`CHECK (account_a_id < account_b_id)`、
--     `CHECK (created_by = account_a_id OR created_by = account_b_id)` 与
--     `idx_conversation_direct_pair` 唯一索引都是 direct 专属语义，SQLite 无法经
--     ALTER TABLE 修改 CHECK / 把唯一索引改成部分索引，因此按官方流程在同一事务内
--     RENAME → CREATE → 复制 → DROP 完成：
--     - type 扩展登记 group（M019 头注「群会话随 T-P6-01 以新增迁移扩展枚举」的落点）；
--     - 三处 direct 专属约束改为**按 type 生效**的条件约束 / 部分索引——direct 行语义
--       一字不变（无序对规范化 + 双方唯一 + created_by 必须为参与者），group 行不再
--       受双方语义约束（群成员是独立授权表 group_member，附录 F）；
--     - group 行保留 account_a_id / account_b_id NOT NULL 并统一填创建者：这两列在群
--       会话上不承载成员语义，保留非空是为了沿用既有的行结构（Conversation 模型字段
--       可空化会波及全部消息 / 已读 / 同步 / 动态读取面，属无收益的扩散改动）。
--       **成员判定绝不读这两列**——ConversationService 对 type='group' 一律走
--       group_member（D-A-093 第 4 条 / D-A-094）。
--     - 行数据 / 索引 / 子表外键（message / message_read_position / ...）全部保留。
-- (2) group_conversation：群资料与状态行，与 conversation 行一对一（独立表而非给
--     conversation 加列：群属性不进入 direct 行的字段空间，附录 F 实体分离）。
--     成员资格 / 角色 / 加入退出移除记录在 group_member（M029）；举报与处置在 M030 / M031。
--     last_seq 镜像 conversation.last_seq（与群消息写入同事务刷新，FR-GRP-003「服务端
--     最后消息序号」），不设第二套序号分配机制（计划书 4.2 序号唯一事实源）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE group_conversation; 并按 M019 原
--   口径重建 conversation 表——注意旧口径 type CHECK 拒绝 group 行，重建前必须先清理
--   群会话与其消息行（群会话在旧版本无消费路径）。

-- legacy_alter_table=ON：同 M026——现代 SQLite 在 RENAME 时会把子表的 REFERENCES 子句
-- 一并改写，DROP 旧表后子表外键悬空（prepare 即报 no such table）。legacy 模式不改写
-- 引用子句，重建同名表后外键自然落到新表。
PRAGMA legacy_alter_table=ON;

ALTER TABLE conversation RENAME TO conversation_pre_m028;

CREATE TABLE conversation (
    conversation_id TEXT    PRIMARY KEY
        CHECK (conversation_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    type            TEXT    NOT NULL CHECK (type IN ('direct', 'group')),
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
    -- direct 专属：无序对规范化（M019 原口径，逐字保留）
    CHECK (type <> 'direct' OR account_a_id < account_b_id),
    -- direct 专属：创建者必须是参与者（M019 原口径，逐字保留）；群会话创建者另有
    -- group_conversation.created_by 与 group_member owner 行承载（M029）
    CHECK (type <> 'direct' OR created_by = account_a_id OR created_by = account_b_id),
    CHECK ((last_seq IS NULL AND last_message_at IS NULL) OR (last_seq IS NOT NULL AND last_message_at IS NOT NULL))
);

INSERT INTO conversation (conversation_id, type, account_a_id, account_b_id, created_by, last_seq,
                          last_message_at, created_at, updated_at, row_version)
SELECT conversation_id, type, account_a_id, account_b_id, created_by, last_seq,
       last_message_at, created_at, updated_at, row_version
FROM conversation_pre_m028;

DROP TABLE conversation_pre_m028;

-- direct 双方唯一：改为部分索引（仅 direct 行），群会话不受「双方」语义约束
CREATE UNIQUE INDEX idx_conversation_direct_pair ON conversation (account_a_id, account_b_id)
    WHERE type = 'direct';
CREATE INDEX idx_conversation_a ON conversation (account_a_id, type, last_seq);
CREATE INDEX idx_conversation_b ON conversation (account_b_id, type, last_seq);

-- ---------------------------------------------------------------------------
-- group_conversation：群资料与状态（FR-GRP-001 / 003 / 008）
-- ---------------------------------------------------------------------------
-- 与 conversation 行一对一（conversation_id 主键 + 外键）：会话行承载消息归属与序号，
-- 本表承载群语义。成员资格**不在本表**（独立授权表 group_member，M029 / 附录 F）。
-- status：active=正常；dissolved=已解散（终态，行保留审计；解散后的历史读取范围与
--   投递面随 T-P6-03 / T-P6-04 接线，本任务只提供状态位与判定口径）。
-- 首版无跨服成员（FR-GRP-008）：群行含 server_id 以显式记录归属实例，邀请解析遇到
--   其他服务器标识由发现域既有 OCH-3003 明确拒绝（不新增拒绝路径）。
CREATE TABLE group_conversation (
    conversation_id TEXT    PRIMARY KEY
        REFERENCES conversation (conversation_id)
        CHECK (conversation_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    server_id       TEXT    NOT NULL
        REFERENCES server_identity (server_id),
    name            TEXT    NOT NULL CHECK (length(TRIM(name)) >= 1 AND length(name) <= 64),
    created_by      TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (created_by GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    status          TEXT    NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'dissolved')),
    -- 来源追溯（H06 / FR-ACC-013 / T-P5-01 覆盖检查）：建群是账号动作，恒有来源
    source          TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id   TEXT,
    last_seq        INTEGER CHECK (last_seq IS NULL OR last_seq >= 1),
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

-- M030 · Report（举报 / FR-GOV / SEC-009 / SEC-021 / 计划书 5.2 M028—M031 / T-P6-01）
--
-- 本迁移只建**数据模型**：举报入口、处置流水与对外接口随 T-P6-09 治理任务（计划书
-- 3.73 行「治理：举报 / 屏蔽 / 违规处置」），白名单硬门禁下本任务不为未登记路由造服务。
--
-- 判据锚点：
-- - **双向适用**（SEC-021 / 计划书 5.2「举报双向适用」）：reporter 与 target 均为账号 ID，
--   表结构上不区分方向、不因账号类型或成员角色而不同；唯一禁止的是举报自己
--   （CHECK reporter <> target，不是「双向」的限制而是无意义动作的拒绝）；
-- - 举报对象两类：消息（message）与动态（moment）——resource_type 封闭枚举 +
--   resource_id，与既有事件信封的 resource_type / resource_id 同口径；
-- - 群内举报与一对一会话内举报同表同口径（FR-GRP-007「管理员可按举报事后处置单个
--   账号或消息」）：conversation_id 可空（动态举报无会话）；
-- - 状态四态：open=待处理；resolved=已处置；dismissed=判定不违规；withdrawn=举报人撤回。
--   处置结果只在 moderation_action（M031）落流水，本表不复制处置结论细节；
-- - 同一举报人对同一资源的重复举报去重（唯一约束 + 领域层幂等，T-P6-09 接线）：
--   表级唯一约束保证「重复业务结果不产生第二行」（AC-11 同口径）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE report;（举报历史随之丢失；
--   引用它的 moderation_action 需先按 M031 回滚）。

CREATE TABLE report (
    report_id       TEXT    PRIMARY KEY
        CHECK (report_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    reporter_account_id TEXT NOT NULL
        REFERENCES account (account_id)
        CHECK (reporter_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    target_account_id   TEXT NOT NULL
        REFERENCES account (account_id)
        CHECK (target_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    resource_type   TEXT    NOT NULL CHECK (resource_type IN ('message', 'moment', 'account')),
    resource_id     TEXT    NOT NULL
        CHECK (resource_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    conversation_id TEXT    REFERENCES conversation (conversation_id),
    reason_code     TEXT    NOT NULL CHECK (reason_code IN (
                        'spam', 'harassment', 'illegal', 'impersonation', 'other')),
    reason_detail   TEXT    CHECK (reason_detail IS NULL OR length(reason_detail) <= 1000),
    status          TEXT    NOT NULL DEFAULT 'open'
        CHECK (status IN ('open', 'resolved', 'dismissed', 'withdrawn')),
    -- 来源追溯（H06 / T-P5-01 覆盖检查 / SEC-021 举报双向适用）：举报恒由某个凭证提交
    source          TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id   TEXT,
    occurred_at     TEXT    NOT NULL CHECK (occurred_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    -- 举报自己无意义（不是「双向」的限制：任意账号组合之间两个方向都可成立）
    CHECK (reporter_account_id <> target_account_id),
    -- 动态举报无会话；消息举报必须带会话（便于处置时定位上下文）
    CHECK ((resource_type = 'message') = (conversation_id IS NOT NULL) OR resource_type = 'account')
);

-- 同一举报人对同一资源只产生一行（重复提交返回首次结果，AC-11 同口径）
CREATE UNIQUE INDEX idx_report_reporter_resource
    ON report (reporter_account_id, resource_type, resource_id);
-- 处置面：按状态取待处理举报（keyset 游标以 report_id 升序，手册 2.6）
CREATE INDEX idx_report_status ON report (status, report_id);
-- 被举报对象的历史处置面（双向适用：同一 target 可被多人举报）
CREATE INDEX idx_report_target ON report (target_account_id, status);

-- M031 · ModerationAction（违规处置流水 / SEC-009 / SEC-021 / 计划书 5.2 / T-P6-01）
--
-- 本迁移只建**数据模型**：处置动作的对外入口随 T-P6-09 治理任务（管理员专属能力
-- `admin.*` 永不授予任何账号凭证，H08 / OCH-3005，已由 T-P1-11 与 T-P5-09 SEC-008/021
-- 断言）。
--
-- 判据锚点：
-- - **不可冒充**（SEC-021「管理员处置不得冒充账号发布内容」）：本表只记录管理员对
--   举报 / 账号 / 消息的处置动作与理由，**不产生任何 message / moment 业务行**——
--   处置不是「以某个账号身份发言」，结构上即杜绝冒充；
-- - 动作五态封闭枚举：warn=警示；remove_content=移除内容；mute=限制发言；
--   suspend=暂停账号；ban=封禁账号（与既有 registration_source_ban 的来源封禁不同：
--   这是对账号的处置，二者互不替代）；
-- - 一行处置对应一条举报（report_id 必填）：处置必须有举报依据，不做无来源处置
--   （管理员不能凭主观直接处置，与 FR-GOV 口径一致）；账号级处置同样由举报触发；
-- - 处置结果与举报状态同事务更新（T-P6-09 接线）：report.status → resolved；
-- - 审计：acted_by 为管理员主体标识（管理员凭证体系随 `/api/admin/v1` 契约登记批次），
--   occurred_at 必填，行只追加不修改（无 UPDATE 入口，处置不可撤销改写，只能追加
--   反向处置动作）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE moderation_action;（处置流水
--   随之丢失——这是审计口径的损失，回滚前必须导出）。

CREATE TABLE moderation_action (
    action_id       TEXT    PRIMARY KEY
        CHECK (action_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    report_id       TEXT    NOT NULL UNIQUE
        REFERENCES report (report_id),
    action          TEXT    NOT NULL CHECK (action IN (
                        'warn', 'remove_content', 'mute', 'suspend', 'ban')),
    target_account_id TEXT  NOT NULL
        REFERENCES account (account_id)
        CHECK (target_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    -- 处置对象资源（remove_content 时必填；其余动作为空）
    resource_type   TEXT    CHECK (resource_type IS NULL OR resource_type IN ('message', 'moment')),
    resource_id     TEXT,
    reason          TEXT    NOT NULL CHECK (length(TRIM(reason)) >= 1 AND length(reason) <= 1000),
    -- 管理员主体标识（管理员凭证体系随 /api/admin/v1 契约登记；此处只留标识，不引用
    -- account 表——管理员不是「某一账号以自身身份发言」，SEC-021 结构上不可冒充）
    acted_by        TEXT    NOT NULL CHECK (length(TRIM(acted_by)) >= 1 AND length(acted_by) <= 64),
    -- 来源追溯（H06 / T-P5-01 覆盖检查）：处置动作恒经管理面写入，登记为 admin
    source          TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id   TEXT,
    occurred_at     TEXT    NOT NULL CHECK (occurred_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    -- 移除内容必须指明被移除的资源；其他动作不得携带（避免含糊处置）
    CHECK (
        (action = 'remove_content' AND resource_type IS NOT NULL AND resource_id IS NOT NULL)
        OR (action <> 'remove_content' AND resource_type IS NULL AND resource_id IS NULL)
    )
);

CREATE INDEX idx_moderation_action_target ON moderation_action (target_account_id, occurred_at);

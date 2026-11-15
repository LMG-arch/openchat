-- M033 · GovernanceAccountBan（账号封禁状态 / FR-GOV-001 / 005 / SEC-021 / AC-13 / AC-37 /
--   计划书 7.5 T-P6-09）
--
-- 判据锚点：
-- - **封禁与解封需要「当前状态」而不能只靠只追加流水**：M031 `moderation_action` 的 `action`
--   是封闭五态（warn / remove_content / mute / suspend / ban）且**无 UPDATE 入口**（只追加审计），
--   无法表达「该账号当前是否处于封禁中」。本表单行承载一个账号的当前封禁状态，
--   `banned_at` / `lifted_at` 两列区分三态：无行 = 从未封禁；`lifted_at IS NULL` = 封禁中；
--   `lifted_at IS NOT NULL` = 已解封（行保留，可追溯，不删除）。
-- - **不改 M030 / M031**：举报与处置流水表语义零变化，封禁仍然必须由举报触发
--   （`report_id` 必填并引用 report）；本表只补「当前状态」的读取面。
-- - **即时生效**（AC-13 / FR-GOV-005）：封禁时同事务吊销该账号全部 Agent 凭证与设备会话
--   （`agent_credential` / `device_session` 的现有吊销能力），并阻止新的封禁期写操作。
-- - **不冒充**（SEC-021 / DoD）：本表与 M031 一样**不产生任何 message / moment 业务行**，
--   管理员处置不改变被处置账号的作者归属与内容。
-- - 来源追溯（H06 / T-P5-01 覆盖检查）：source 恒为 admin，credential_id 记管理员令牌标识。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE governance_account_ban;——封禁状态随之
--   丢失（账号将回到未封禁判定）。处置审计流水在 M031 中保留不受影响。

CREATE TABLE governance_account_ban (
    account_id      TEXT    PRIMARY KEY
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    -- 触发本次封禁的举报（处置必须有举报依据，与 M031 同口径：不做无来源处置）
    report_id       TEXT    NOT NULL
        REFERENCES report (report_id),
    banned_at       TEXT    NOT NULL CHECK (banned_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    -- 解封时刻；NULL = 封禁中。解封后行保留（不删除，可追溯）
    lifted_at       TEXT    CHECK (lifted_at IS NULL OR lifted_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    ban_reason      TEXT    NOT NULL CHECK (length(TRIM(ban_reason)) >= 1 AND length(ban_reason) <= 1000),
    lift_reason     TEXT    CHECK (lift_reason IS NULL OR (length(TRIM(lift_reason)) >= 1 AND length(lift_reason) <= 1000)),
    -- 管理员主体标识（与 M031 同口径：不引用 account 表，结构上杜绝「以账号身份发言」）
    acted_by        TEXT    NOT NULL CHECK (length(TRIM(acted_by)) >= 1 AND length(acted_by) <= 64),
    lifted_by       TEXT    CHECK (lifted_by IS NULL OR (length(TRIM(lifted_by)) >= 1 AND length(lifted_by) <= 64)),
    source          TEXT    NOT NULL CHECK (source IN ('admin')),
    credential_id   TEXT,
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    -- 解封三要素必须同时在场或同时缺席（避免「解封了但没记谁解的」半记录）
    CHECK (
        (lifted_at IS NULL AND lift_reason IS NULL AND lifted_by IS NULL)
        OR (lifted_at IS NOT NULL AND lift_reason IS NOT NULL AND lifted_by IS NOT NULL)
    ),
    -- 解封不得早于封禁
    CHECK (lifted_at IS NULL OR lifted_at >= banned_at)
);

-- 封禁中的账号查询（鉴权面每次实时读，不缓存）
CREATE INDEX idx_governance_ban_active ON governance_account_ban (banned_at, lifted_at);

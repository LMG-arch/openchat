-- M034 · PushToken（设备推送令牌登记 / KI-011 / 规格 C26、637、1117、1937 行 /
--   CFG-45、CFG-46 / AC-22 的系统通知段 / T-P5-08 → T-P8-01）
--
-- 判据锚点：
-- - **令牌是通知渠道的目标，不是业务主数据**（规格 637 行「通知不保存业务主数据，未配置推送
--   不影响聊天」）：本表只回答「给哪个账号的哪些设备发系统通知」，不参与消息入库、事件投递、
--   授权判定与同步游标；删除或撤销一行令牌**不改变任何业务事实**。
-- - **令牌必须绑定唯一账号**（SEC-012 / SEC-015 水平越权口径）：同一 `(provider, token)`
--   只允许一个账号登记（唯一索引），跨账号抢用必须在写面被拒（`OCH-4001`），绝不静默迁移
--   归属——否则等于把别人的设备变成自己的通知出口。
-- - **撤销保留行、不删除**（与 M030 / M031 / M033 同口径的审计可追溯）：`revoked_at` 非空
--   表示该令牌已不可用（用户主动撤销 / 适配器报不可重试失败后自愈），行永久保留；
--   再次登记同一令牌视为新行（旧行仍是撤销态），历史可回溯。
-- - **零新增配置变量**：CFG-01—64 封闭，推送相关只有 CFG-45 / CFG-46（适配器标识与凭证
--   环境变量名），令牌面不引入任何 `OCH_*` 新变量（D-A-203）。
-- - **来源追溯**（H06 / T-P5-01 覆盖检查）：`source` / `credential_id` 必有，与同事务的
--   api_request 审计行共同构成追溯链；管理员面不经本表（令牌只能由账号自己的凭证登记）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE push_token;——全部令牌登记随之丢失，
--   系统通知退回「无目标可投递」（未配置 / 无令牌都是合法降级，核心聊天不受影响）。

CREATE TABLE push_token (
    token_id        TEXT    PRIMARY KEY
        CHECK (token_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    -- 令牌归属账号（令牌只服务该账号的系统通知）
    account_id      TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    -- 厂商通道标识（封闭两态：FCM 与国内厂商通道，规格 C26 / 1338 行）
    provider        TEXT    NOT NULL CHECK (provider IN ('fcm', 'vendor')),
    -- 平台标识（封闭三态；web 仅代表浏览器推送端点，不引入新通道）
    platform        TEXT    NOT NULL CHECK (platform IN ('android', 'ios', 'web')),
    -- 厂商令牌本体（不透明字符串；长度上限按厂商最长令牌留余量，下限拒绝空白）
    token           TEXT    NOT NULL CHECK (length(token) >= 8 AND length(token) <= 4096),
    -- 关联设备标识（可选；与设备会话同一概念但**不引用** device_session 表，
    -- 避免「撤销会话即丢通知目标」的耦合——撤销令牌是独立动作）
    device_id       TEXT    CHECK (device_id IS NULL OR (length(device_id) >= 1 AND length(device_id) <= 128)),
    registered_at   TEXT    NOT NULL CHECK (registered_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    -- 撤销时刻；NULL = 活跃可用。撤销后行保留（可追溯，不删除）
    revoked_at      TEXT    CHECK (revoked_at IS NULL OR revoked_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    -- 来源追溯（H06 / T-P5-01 覆盖检查）：令牌恒由账号自己的凭证登记
    source          TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web')),
    credential_id   TEXT,
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    -- 撤销时间不得早于登记时间（结构上拒绝倒流）
    CHECK (revoked_at IS NULL OR revoked_at >= registered_at)
);

-- 跨账号抢占守卫：同一厂商的同一令牌只允许一行（SEC-012 水平越权的结构兜底）
CREATE UNIQUE INDEX ux_push_token_provider_token ON push_token (provider, token);

-- 通知投递面：按账号取活跃令牌（partial index 只覆盖 revoked_at IS NULL 的行）
CREATE INDEX idx_push_token_active_by_account
    ON push_token (account_id, provider, platform)
    WHERE revoked_at IS NULL;

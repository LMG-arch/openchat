-- M032 · AccountDeletion + AccountDeletionConfirmation（FR-STS-004 / FR-ACC-016 /
--   CFG-29 / H15 / 13.7 / 附录 K / T-P6-07 Agent 自助注销）。
--
-- 判据锚点：
-- - **冷却期可撤销**（AC-36 / CFG-29）：account_deletion 单行承载当前注销申请，
--   `cooldown_seconds` 在申请时**快照**进本表（CFG-29「已有进行中的注销按原值执行」），
--   此后修改配置只影响新申请；`cooldown_ends_at = started_at + cooldown_seconds` 由服务端
--   时间给出（客户端不得自述）。
-- - **不强制真人二次确认**（FR-STS-003 / H15）：二次确认落成**一次性确认凭证**而不是人工
--   审批环节——account_deletion_confirmation 只存凭证的 SHA-256 摘要（明文只在签发响应中
--   返回一次），绑定签发账号，过期 / 已用 / 跨账号一律拒绝。账号在冷却期内保持 `active`，
--   冷却到期未撤销才真正进入 `deactivated` 终态（账号状态单调性 account.active →
--   deactivating → deactivated 不可回退，D-A-116）。
-- - **强审计留痕**（FR-STS-004）：两表均带 source / credential_id / 时间戳 / row_version，
--   与同事务的 api_request 审计行共同构成追溯链（H06）。
-- - **状态只前进**：`cooling` → `completed` 单向；`completed` 行永久保留（终结凭据），
--   撤销只允许在 `cooling` 期发生（撤销后行删除，回到「无进行中注销」）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE account_deletion_confirmation;
--   DROP TABLE account_deletion;——进行中的注销申请随之丢失（这些账号将停在原状态，
--   不会产生半注销：完成动作本身是单事务）。

CREATE TABLE account_deletion (
    account_id        TEXT    PRIMARY KEY
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    status            TEXT    NOT NULL CHECK (status IN ('cooling', 'completed')),
    -- 本次申请所用的确认凭证摘要（1 次签发只用 1 次；完成行保留以支撑回溯）
    confirmation_token_hash TEXT NOT NULL
        CHECK (length(confirmation_token_hash) = 64),
    -- CFG-29 快照：申请时的冷却秒数（禁止 0，CFG-29 明文）
    cooldown_seconds  INTEGER NOT NULL CHECK (cooldown_seconds >= 1),
    started_at        TEXT    NOT NULL CHECK (started_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    cooldown_ends_at  TEXT    NOT NULL CHECK (cooldown_ends_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    completed_at      TEXT    CHECK (completed_at IS NULL OR completed_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    -- 来源追溯（H06 / T-P5-01 覆盖检查）：申请恒由某个凭证发起
    source            TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id     TEXT,
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    -- 完成时间与终态必须一致（cooling 不得带完成时间；completed 必须带）
    CHECK ((status = 'cooling' AND completed_at IS NULL)
        OR (status = 'completed' AND completed_at IS NOT NULL)),
    -- 冷却结束时刻必须晚于申请时刻（0 冷却被 CFG-29 禁止，此处结构上再兜一层）
    CHECK (cooldown_ends_at > started_at)
);

-- 到期推进面（后台轮次 / 惰性推进按冷却结束时刻取行，keyset 以 account_id 决胜）
CREATE INDEX idx_account_deletion_due ON account_deletion (status, cooldown_ends_at, account_id);

CREATE TABLE account_deletion_confirmation (
    account_id        TEXT    PRIMARY KEY
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    -- 只存摘要：明文凭证只在签发响应中返回一次（SEC-020 防凭证被截获后重放）
    token_hash        TEXT    NOT NULL UNIQUE
        CHECK (length(token_hash) = 64),
    issued_at         TEXT    NOT NULL CHECK (issued_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    expires_at        TEXT    NOT NULL CHECK (expires_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    -- 一次性：用掉即写 consumed_at，再次提交同一凭证即拒绝（幂等二次确认 H15）
    consumed_at       TEXT    CHECK (consumed_at IS NULL OR consumed_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    source            TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id     TEXT,
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    CHECK (expires_at > issued_at)
);

-- M012 · AgentCredential 最近使用、停用状态与轮换前值（规格 11 / FG-06 / SEC-019 / T-P1-03）
-- last_used_at：凭证最近一次校验通过的时间（真人凭证页可查看「最近使用」，SEC-019）。
-- disabled_at：停用状态标记（一键停用全部 / 单独停用；SEC-019、FR-ACC-014）。与吊销 revoked_at
--   区分：吊销对应 OCH-2003（凭证已吊销），停用与轮换前值对应 OCH-2004（凭证已停用）；
--   两态并存时以吊销为优先判定（先吊销后停用的凭证回答 OCH-2003）。
-- previous_token_hash：轮换前一次凭证值的哈希（只存哈希，H23）。轮换后旧值必须立即失效且
--   判定为 OCH-2004「轮换后旧值失效」，因此保留一步前值用于识别；再早的历史值不保留，
--   按「未知凭证」回答 OCH-2001，不泄露凭证轮换代数。
-- 回滚说明（R30）：如需回滚，由新迁移重建 agent_credential 表（SQLite 不支持 DROP COLUMN 时
--   采用 12 步重建流程）；停用状态、最近使用与轮换前值随之丢失，凭证哈希与绑定关系保留。

ALTER TABLE agent_credential ADD COLUMN last_used_at TEXT
    CHECK (last_used_at IS NULL OR last_used_at GLOB
        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z');

ALTER TABLE agent_credential ADD COLUMN disabled_at TEXT
    CHECK (disabled_at IS NULL OR disabled_at GLOB
        '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z');

ALTER TABLE agent_credential ADD COLUMN previous_token_hash TEXT
    CHECK (previous_token_hash IS NULL OR length(previous_token_hash) > 0);

-- 轮换前值唯一：任意时刻同一个凭证值只能对应一份凭证，避免旧值被两个凭证 ID 同时认领。
CREATE UNIQUE INDEX idx_agent_credential_previous_token
    ON agent_credential (previous_token_hash)
    WHERE previous_token_hash IS NOT NULL;

-- M014 · RegistrationSourceBan（规格 10.12 自助注册风控 / FR-ACC-011 / SEC-016 / T-P1-04）
-- 自助注册来源封禁：异常来源（批量刷号、滥用邀请等）由管理员处置后按来源标识拒绝新注册。
-- 以 source_identifier 为主键（来源标识即封禁对象，非账号）；expires_at 为空表示永久封禁。
-- 封禁只作用于自助注册新入口：已注册账号与已签发凭证完全不受影响（CFG-25 关闭口径同理）。
-- 自动封禁阈值不在本层发明：达到配额 / 速率的来源先被拒绝（CFG-27 / CFG-28 两道闸），
-- 是否升级为封禁属管理员处置（治理域，T-P6），避免代码自造风控数值。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE registration_source_ban;，封禁状态随之解除，
--   已注册账号不受影响。

CREATE TABLE registration_source_ban (
    source_identifier TEXT    PRIMARY KEY CHECK (length(source_identifier) > 0),
    reason            TEXT    NOT NULL CHECK (length(reason) > 0),
    expires_at        TEXT    CHECK (expires_at IS NULL OR expires_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

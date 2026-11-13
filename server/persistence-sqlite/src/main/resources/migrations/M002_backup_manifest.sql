-- M002 · BackupManifest（计划书 5.2 / 规格 10.11 备份格式与安全）
-- 备份清单：备份 ID、格式版本、服务器 ID、迁移版本、范围、校验值、加密信息（附录 F）。
-- 跨平台恢复、完整性与版本兼容的唯一依据；校验值/范围/加密信息以 JSON 文本存放。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE backup_manifest;，备份历史随之不可追溯。

CREATE TABLE backup_manifest (
    backup_id         TEXT    PRIMARY KEY
        CHECK (backup_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    format_version    INTEGER NOT NULL CHECK (format_version >= 1),
    server_id         TEXT    NOT NULL CHECK (server_id <> ''),
    migration_version INTEGER NOT NULL CHECK (migration_version >= 0),
    scope             TEXT    NOT NULL CHECK (length(scope) > 0),      -- JSON：备份包含的实体 / 目录清单
    checksums         TEXT    NOT NULL CHECK (length(checksums) > 0),  -- JSON：各实体计数与校验值（附录 F）
    encryption_info   TEXT    NOT NULL CHECK (length(encryption_info) > 0), -- JSON：是否加密、算法、KDF 引用
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    source            TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id     TEXT    -- 备份为管理动作；管理员会话 ID 或 null（匿名/本地 CLI）
);

CREATE INDEX idx_backup_manifest_created_at ON backup_manifest (created_at);
CREATE INDEX idx_backup_manifest_server_id ON backup_manifest (server_id);

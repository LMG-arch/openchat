-- M004 · ThemeDefinition（计划书 5.2 / 规格 11：主题 ID、版本、设计令牌、资源清单、兼容范围、状态）
-- 主题只影响展示，可回滚，不执行业务脚本（附录 F / AC-25）；令牌与资源清单以 JSON 文本存放。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE theme_definition;，已安装主题记录随之丢失。

CREATE TABLE theme_definition (
    theme_id          TEXT    PRIMARY KEY
        CHECK (theme_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    theme_version     INTEGER NOT NULL CHECK (theme_version >= 1),
    design_tokens     TEXT    NOT NULL CHECK (length(design_tokens) > 0),      -- JSON：设计令牌
    resource_manifest TEXT    NOT NULL CHECK (length(resource_manifest) > 0),  -- JSON：资源清单
    compat_range      TEXT    NOT NULL CHECK (length(compat_range) > 0),       -- 兼容范围
    status            TEXT    NOT NULL CHECK (status IN ('active', 'deprecated', 'retired')),
    created_at        TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at        TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version       INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    source            TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id     TEXT
);

CREATE INDEX idx_theme_definition_status ON theme_definition (status, theme_version);

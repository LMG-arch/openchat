-- M027 · Moment（FR-MOM-001—016 / 附录 11 Moment·MomentAudience·MomentMedia·Comment·Like·Draft /
-- 计划书 7.5 T-P4-01）
-- 空间动态六表（计划书 10.11 P4 批次；计划书原 M023—M027 编号已由事件投递 / 媒体 /
-- 转写 / 消息媒体引用批次实际占用，本迁移按实际序列接续，见 decisions-auto D-A-072）。
-- moment：正文可空串（纯图动态 FR-MOM-001 三形态之一）。「空动态禁止」= 正文空白且无
--   媒体的跨表条件，无法用单表 CHECK 表达，由领域层 MomentService.publish 写入前守卫
--   （OCH-1007，同 M022 引用 / 转发互斥先例）；字数（CFG-36）与图数（CFG-37）上限可由
--   部署配置调整，不写死进 CHECK，由领域层按启动期注入上限守卫（OCH-1007，FR-MOM-003）。
-- audience_scope / current_audience_version：最新受众快照指针（FR-MOM-014 修改受众保存
--   新版本快照并重新鉴权）；历史快照行永不删除（可追溯，DoD「受众快照版本可追溯」）。
-- moment_audience：受众快照行，PK (moment_id, snapshot_version, target_account_id)；
--   target_account_id 非 specified 范围时写作者自身账号哨兵行（单行表达范围语义；
--   空串哨兵会违反 FK→account，作者哨兵保持外键与 UUID GLOB 守卫完整，D-A-072），
--   快照行 scope 列承载范围语义、target 列仅 specified 范围参与鉴权读取；
--   目标账号必须为本实例账号（FK + OCH-1003 领域守卫，errors.yaml）；账号类型不参与
--   过滤（FR-MOM-016）。
-- moment_media：动态图片引用（FR-MED-004 第二步「动态引用」/ 附录 F 引用模型），图片顺序
--   稳定（FR-MOM-009 复合主键 (moment_id, position)）；引用行删除不级联（媒体撤销守卫
--   随 MediaService 引用计数）；上限不写死（CFG-37 可调），position 仅守卫非负。
-- moment_comment：评论（FR-MOM-010）；status 独立列（评论删除不在规格 1486「独立存储」
--   清单内，status 列保留原文审计即可，与 moment 删除同口径）；可见性继承原动态受众
--   （FR-MOM-015）由领域层逐次鉴权，不在表上冗余。
-- moment_like：点赞（FR-MOM-010），PK (moment_id, account_id) 天然唯一——重复点赞被
--   约束拒绝（附录 11「需唯一约束」），取消点赞删行（语义两清，手册 FG-14）。
-- moment_draft：草稿（FR-MOM-008 发布失败保留草稿可恢复），按（所有者, 类型）一行
--   upsert（附录 11 Draft 无独立 ID）；media_ids 为 JSON 数组（草案媒体未受理，不强加
--   FK——发布时逐个按媒体引用守卫重新校验，D-A-072）；json_valid 表级守卫防脏数据。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE 六表；动态内容随表删除（按删除
--   与审计规则，备份先于回滚）。

CREATE TABLE moment (
    moment_id        TEXT    PRIMARY KEY
        CHECK (moment_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    author_account_id TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (author_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    content          TEXT    NOT NULL,
    audience_scope   TEXT    NOT NULL CHECK (audience_scope IN ('all_contacts', 'specified', 'self_only')),
    current_audience_version INTEGER NOT NULL CHECK (current_audience_version >= 1),
    status           TEXT    NOT NULL CHECK (status IN ('active', 'deleted')),
    source           TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id    TEXT,
    created_at       TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at       TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version      INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1)
);

CREATE INDEX idx_moment_author_time ON moment (author_account_id, created_at DESC);

CREATE TABLE moment_audience (
    moment_id        TEXT    NOT NULL
        REFERENCES moment (moment_id),
    snapshot_version INTEGER NOT NULL CHECK (snapshot_version >= 1),
    scope            TEXT    NOT NULL CHECK (scope IN ('all_contacts', 'specified', 'self_only')),
    target_account_id TEXT   NOT NULL
        REFERENCES account (account_id)
        CHECK (target_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    created_at       TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    PRIMARY KEY (moment_id, snapshot_version, target_account_id)
);

CREATE INDEX idx_moment_audience_target ON moment_audience (target_account_id, snapshot_version);

CREATE TABLE moment_media (
    moment_id        TEXT    NOT NULL
        REFERENCES moment (moment_id),
    position         INTEGER NOT NULL CHECK (position >= 0),
    media_id         TEXT    NOT NULL
        REFERENCES media_asset (media_id),
    PRIMARY KEY (moment_id, position)
);

CREATE INDEX idx_moment_media_media ON moment_media (media_id);

CREATE TABLE moment_comment (
    comment_id       TEXT    PRIMARY KEY
        CHECK (comment_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    moment_id        TEXT    NOT NULL
        REFERENCES moment (moment_id),
    author_account_id TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (author_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    content          TEXT    NOT NULL CHECK (length(TRIM(content)) > 0),
    status           TEXT    NOT NULL CHECK (status IN ('active', 'deleted')),
    source           TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id    TEXT,
    created_at       TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at       TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z')
);

CREATE INDEX idx_moment_comment_moment ON moment_comment (moment_id, created_at);
CREATE INDEX idx_moment_comment_author ON moment_comment (author_account_id);

CREATE TABLE moment_like (
    moment_id        TEXT    NOT NULL
        REFERENCES moment (moment_id),
    account_id       TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    source           TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id    TEXT,
    created_at       TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    PRIMARY KEY (moment_id, account_id)
);

CREATE INDEX idx_moment_like_account ON moment_like (account_id, created_at);

CREATE TABLE moment_draft (
    owner_account_id TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (owner_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    draft_type       TEXT    NOT NULL CHECK (draft_type IN ('moment')),
    content          TEXT    NOT NULL,
    media_ids        TEXT    NOT NULL CHECK (json_valid(media_ids)),
    updated_at       TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    PRIMARY KEY (owner_account_id, draft_type)
);

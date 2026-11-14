-- M024 · MediaAsset（附录 F MediaAsset / 计划书 5.2 媒体批次判据 / T-P3-01）
-- 媒体资产行（FR-MED-001 / 004 / FR-ACC-003 受控存储）：媒体 ID、所有者账号、类型、
--   存储位置、尺寸、时长、状态、校验值——所有权、引用与处理状态可追踪（附录 F 判据）。
-- storage_key：受控存储内部相对键（originals/<media_id>，锚定 OCH_DATA_DIR/media/，
--   CFG-09 派生只读）；相对键随数据根目录整体搬迁（10.16.4），绝对路径不入库。
-- sha256：内容校验值（FR-MED-001）；pending 无内容时为 NULL，available / deleted 固化。
--   实测类型 / 大小 / 尺寸 / 时长由服务端从字节内容复核（规格 I.5 服务端必须复核，
--   不采信客户端自报），伪造类型与越权访问被拒（计划书 5.2 媒体批次判据）。
-- status：pending（已申请未上传）→ available（内容已受理）→ deleted（所有者撤销访问
--   授权，行保留审计，available 撤销时文件移除，附录 F 不覆盖原记录；pending 撤销的
--   deleted 行无校验值——撤销的是上传授权本身）。
-- width / height / duration_ms 互斥由表级 CHECK 固化：image 必带尺寸不带时长，
--   voice 必带时长不带尺寸。
-- 媒体引用表（消息 / 动态对 MediaAsset 的引用与排序位置）随引用方任务（T-P3-05）
--   新迁移登记，不在无生产者时预留空表。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE media_asset;，媒体元数据随之丢失。

CREATE TABLE media_asset (
    media_id         TEXT    PRIMARY KEY
        CHECK (media_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    owner_account_id TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (owner_account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    media_type       TEXT    NOT NULL CHECK (media_type IN ('image', 'voice')),
    format           TEXT    NOT NULL CHECK (format IN ('jpeg', 'png', 'webp', 'wav', 'mp4')),
    storage_key      TEXT    NOT NULL CHECK (length(storage_key) >= 1 AND length(storage_key) <= 256
        AND storage_key NOT GLOB '*[..]*' AND storage_key NOT GLOB '/*' AND storage_key NOT GLOB '\*'),
    size_bytes       INTEGER NOT NULL CHECK (size_bytes >= 1),
    width            INTEGER CHECK (width IS NULL OR width >= 1),
    height           INTEGER CHECK (height IS NULL OR height >= 1),
    duration_ms      INTEGER CHECK (duration_ms IS NULL OR duration_ms >= 1),
    sha256           TEXT    CHECK (sha256 IS NULL OR (length(sha256) = 64 AND sha256 GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]')),
    status           TEXT    NOT NULL CHECK (status IN ('pending', 'available', 'deleted')),
    source           TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id    TEXT,
    created_at       TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at       TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version      INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    -- 处理状态与字段一致性（附录 F「处理状态可追踪」）：pending 无校验值；
    --   available 固化校验值；deleted 行保留（available 撤销固化校验值不变，
    --   pending 撤销无校验值）。
    CHECK (
        (status = 'pending' AND sha256 IS NULL)
        OR (status = 'available' AND sha256 IS NOT NULL)
        OR status = 'deleted'
    ),
    CHECK (
        (media_type = 'image' AND width IS NOT NULL AND height IS NOT NULL AND duration_ms IS NULL)
        OR (media_type = 'voice' AND width IS NULL AND height IS NULL AND duration_ms IS NOT NULL)
    )
);

CREATE INDEX idx_media_asset_owner ON media_asset (owner_account_id, status);
CREATE UNIQUE INDEX uq_media_asset_storage_key ON media_asset (storage_key);

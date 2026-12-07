-- M038 · AccountProfile 扩展社交资料字段（CHG-034 / D-A-555）
-- 纯向前追加可空列，旧库启动自动平滑前进，零数据丢失。
-- 回滚说明（R30）：如需回滚，由新迁移重建 account_profile 表并省略本批新增列。

ALTER TABLE account_profile ADD COLUMN cover_media_id TEXT
    CHECK (cover_media_id IS NULL
        OR cover_media_id GLOB
        '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]');
ALTER TABLE account_profile ADD COLUMN gender TEXT
    CHECK (gender IS NULL OR gender IN ('unspecified', 'male', 'female', 'other'));
ALTER TABLE account_profile ADD COLUMN birthday TEXT
    CHECK (birthday IS NULL OR birthday GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]');
ALTER TABLE account_profile ADD COLUMN region TEXT;
ALTER TABLE account_profile ADD COLUMN occupation TEXT;
ALTER TABLE account_profile ADD COLUMN website TEXT;
ALTER TABLE account_profile ADD COLUMN tags_json TEXT;

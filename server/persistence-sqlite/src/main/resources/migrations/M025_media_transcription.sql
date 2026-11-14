-- M025 · MediaTranscription（附录 E 语音转写状态机 / FR-AUD-004·005·006 / 计划书 7.4 T-P3-04）
-- 语音转写任务行：一个 voice 媒体资产至多一个转写任务（主键 = media_id，FK → media_asset）。
-- 转写状态与语音消息状态分离（规格 13.3）：任务独立成行，不写 media_asset——转写失败
--   不破坏原媒体（FR-AUD-005：media_asset 行与受控存储文件在此迁移与服务中零写路径）。
-- state（附录 E：待处理 → 处理中 → 成功 / 失败 / 不支持）：pending 已入队未处理；
--   processing 已领取适配器调用中（进程崩溃遗留行由下一轮重取，同 Webhook delivering
--   先例 D-A-049）；succeeded / failed / unsupported 终态。
-- text：转写文本，仅 succeeded 在场；reason：失败 / 不支持原因，仅 failed / unsupported 在场
--   （表级 CHECK 固化，语义不靠约定）。
-- adapter：产生本行结果的适配器标识（CFG-13 OCH_MEDIA_TRANSCRIBE_ADAPTER 登记值，进备份）。
--   转写服务密钥只存服务端（FR-AUD-006），本表不含任何凭证。
-- 事件面：非成功终态转换统一发射 message.transcription_failed（payload.status 区分
--   failed / unsupported，事件类型清单不扩，D-A-063）；成功终态发射
--   message.transcription_completed（载荷含转写文本）。
-- 触发面：voice 媒体 available 同事务入队（CFG-13 未配置 = 不入队，语音照常收发，
--   合法降级，规格附录 I CFG-13）。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE media_transcription;，转写任务
--   状态随之丢失（原媒体不受影响，FR-AUD-005）。

CREATE TABLE media_transcription (
    media_id        TEXT    PRIMARY KEY
        CHECK (media_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]')
        REFERENCES media_asset (media_id),
    state           TEXT    NOT NULL CHECK (state IN ('pending', 'processing', 'succeeded', 'failed', 'unsupported')),
    text            TEXT    CHECK (text IS NULL OR length(text) >= 1),
    reason          TEXT    CHECK (reason IS NULL OR length(reason) >= 1),
    adapter         TEXT    NOT NULL CHECK (length(adapter) >= 1 AND length(adapter) <= 64),
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    -- 状态与字段一致性（语义由表级 CHECK 固化）：succeeded 必带文本不带原因；
    --   failed / unsupported 必带原因不带文本；pending / processing 两者皆无。
    CHECK (
        (state = 'succeeded' AND text IS NOT NULL AND reason IS NULL)
        OR ((state = 'failed' OR state = 'unsupported') AND text IS NULL AND reason IS NOT NULL)
        OR ((state = 'pending' OR state = 'processing') AND text IS NULL AND reason IS NULL)
    )
);

CREATE INDEX idx_media_transcription_state ON media_transcription (state, updated_at);

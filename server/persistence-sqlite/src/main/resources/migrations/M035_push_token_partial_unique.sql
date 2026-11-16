-- M035 · PushToken 唯一索引改为部分唯一（D-A-210 / KI-011 遗留缺口第四处）
--
-- 缺陷：M034 的表注释承诺「撤销保留行、不删除……**再次登记同一令牌视为新行（旧行仍是撤销态），
--   历史可回溯**」，但 `ux_push_token_provider_token` 是**全量唯一**索引
--   （`ON push_token (provider, token)`，无 WHERE 子句），配合 `PushTokenService.ownerOf`
--   不过滤 `revoked_at` 的查询 → 已撤销的令牌**永久不可被任何账号再登记**：
--   设备转手 / 重装后换账号登录，该设备的通知通道永久失效，且表设计不允许删行，
--   运维手段也无法恢复。迁移注释与索引结构自相矛盾（注释承诺的「视为新行」结构上不可能发生）。
--
-- 修正口径（不删行、不改撤销语义、审计可追溯性不变）：
--   唯一约束的真实语义是「**同一时刻一个令牌只能有一个活跃归属**」（SEC-012 / SEC-015），
--   因此改成**部分唯一索引**：只约束 `revoked_at IS NULL` 的行；已撤销行不参与唯一性，
--   与新登记行可以共存（历史行保留，可回溯）。
--
-- 跨账号抢占守卫不减弱：两个账号同时持同一令牌的**活跃**行仍被本索引拒绝（OCH-4001）。
--
-- 回滚说明（R30）：如需回滚，先删除所有 `revoked_at IS NOT NULL` 且与活跃行 (provider, token)
--   重复的行（本迁移允许出现的唯一新形态），再重建 M034 的全量唯一索引。

DROP INDEX ux_push_token_provider_token;

CREATE UNIQUE INDEX ux_push_token_provider_token
    ON push_token (provider, token)
    WHERE revoked_at IS NULL;

-- M036 · Report 唯一索引改为部分唯一（D-A-211 / KI-015）
--
-- 缺陷：M030 的 `idx_report_reporter_resource` 是**全量唯一**索引
--   （`ON report (reporter_account_id, resource_type, resource_id)`，无 WHERE 子句），
--   配合 `ReportService.existing()` 不过滤 `status` 的去重查询 → 举报人**撤回举报后
--   （open → withdrawn），对同一资源再次举报永远不可能成功**：第二次提交拿到的是那条
--   withdrawn 行的回执（created=false），举报队列不会出现新行，也没有任何错误提示，
--   用户以为举报成功而实际静默丢失。
--
-- 修正口径（不删行、不改状态机、审计可追溯性不变）：
--   唯一约束的真实语义是「**同一举报人对同一资源的当前有效举报唯一**」，不是「历史行唯一」。
--   撤回是**举报人自己撤销**的动作，不构成对再次举报的裁决 → 改成**部分唯一索引**，
--   只约束 `status <> 'withdrawn'` 的行；撤回行不参与唯一性，可与新举报行共存（历史可回溯）。
--
-- 为什么 resolved / dismissed 仍阻止重复举报（不放进 WHERE 的放开范围）：
--   这两种是**管理员已作出裁决**的终态，同一举报人重复举报同一资源等于绕过处置结论。
--   只有 withdrawn（本人撤销）不构成裁决，才允许重新举报。这是判据收窄，不是放宽。
--
-- 回滚说明（R30）：如需回滚，先删除所有 `status = 'withdrawn'` 且与「有效行」重复
--   (reporter_account_id, resource_type, resource_id) 的行（本迁移允许出现的唯一新形态，
--   会丢弃撤回历史），再重建 M030 的全量唯一索引。

DROP INDEX idx_report_reporter_resource;

CREATE UNIQUE INDEX idx_report_reporter_resource
    ON report (reporter_account_id, resource_type, resource_id)
    WHERE status <> 'withdrawn';

# openchat 数据库迁移（M001—M004 批次，计划书 5.1 / 5.2）

规则（计划书 5.1 / 手册 R30）：

- 迁移文件按 `M0xx` 单调递增编号，Android 与 JVM 共用同一套迁移版本号，禁止分叉。
- 迁移只允许追加；已发布迁移（本目录下已登记进 `MANIFEST.txt` 的文件）一经发布即冻结，
  禁止就地修改——`openchatctl` 与启动时都会做迁移哈希比对，发现已应用迁移的校验值漂移即拒绝启动。
- 回滚通过新迁移完成，不在原文件上回改；每个迁移文件头部的「回滚说明」注明对应回滚路径。
- 每个迁移在一个独立事务内执行；失败即整体回滚该迁移并拒绝启动，不允许半迁移状态继续服务（OCH-7002）。

批次 M001—M004（P0）：`server_identity`、`backup_manifest`、`api_request`、`theme_definition`。
迁移版本表 `schema_migrations` 由引导程序创建，记录 version / name / checksum / applied_at，
每次启动核对已应用迁移的校验值与 `MANIFEST.txt` 中登记值一致。

变更流程：新增迁移 = 新增 `M0xx_<name>.sql` 文件 + 把 `文件名 sha256` 追加进 `MANIFEST.txt`
（重新计算哈希），禁止修改既有行。列清单与规格第 11 节 / 附录 F 的逐项对照见
`docs/data/schema.md`，由单元测试断言实际列集合一致。

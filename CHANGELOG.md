# Changelog

openchat 的用户可见变更记录。格式遵循 [Keep a Changelog](https://keepachangelog.com/)，版本号遵循语义化版本（MAJOR 仅用于契约破坏性变更；MINOR 为向后兼容的新登记能力；PATCH 为修复与文档）。

契约层变更同时登记在 `contracts/CHANGELOG.md`（含变更 ID、关联任务、FG/CT、破坏性判定与裁决记录）。本文件与 `contracts/CHANGELOG.md`、语义化 tag、`contracts/compat.baseline.json` 对齐。

## [Unreleased]

### Added

- T-P0-04: M001—M004 迁移（server_identity / backup_manifest / api_request / theme_definition）、迁移版本表与迁移哈希比对（R30）、SQLite 引导（WAL / foreign_keys / integrity_check，R81）、统一数据根目录引导（CFG-64，10.16 固定子目录与禁入目录守卫）、备份一致性快照接口（VACUUM INTO，输出目录越界与覆盖拒绝守卫，10.11）。37 项 Kotlin 测试含守卫失效用例全过。
- T-P0-01: 规格 v1.1.3 第 21 节与附录 J 共 41 项开工检查全部通过，输出 `docs/00-freeze-checklist.md`。
- T-P0-02: 仓库骨架（计划书 3.3 目录结构）、Gradle 多模块构建配置、依赖方向静态检查、简化 Git Flow 分支与提交钩子、CHANGELOG 骨架。

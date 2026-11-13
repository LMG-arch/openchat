# openchat 已知问题清单

格式：问题 ID、发现阶段、影响任务、影响 AC、严重度、临时规避、计划解决版本、状态。未解决问题不得从清单中静默删除。

| ID | 发现阶段 | 影响任务 | 影响 AC | 严重度 | 描述 | 临时规避 | 计划解决版本 | 状态 |
|---|---|---|---|---|---|---|---|---|
| KI-001 | P0 | T-P1-09 / T-P2-11 / T-P3-02 / T-P3-03 / T-P4-06 / T-P5-07 / T-P6-10 / T-P7-02 / T-P7-03 | 附录 G 相关 AC | 中 | Android SDK 缺失（详见 docs/blockers.md B-002），Android 模块无法构建；settings.gradle.kts 已条件包含 Android 模块，JVM 管线不受影响 | 进入首个 Android 任务前安装 cmdline-tools + SDK（不自行下载安装，待环境具备）；期间所有非 Android 任务照常推进 | P1 前（T-P1-09 开始时） | 未解决 |

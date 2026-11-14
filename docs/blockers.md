# openchat 断点登记表

登记实施过程中的阻塞断点：位置、影响模块、失败注入结果、修复 T 编号、相关 CT。未解除的断点不得静默删除；解除后在原条目补记解除方式与验证证据。

| ID | 日期 | 位置 | 影响 | 类型 | 状态 | 修复/解除记录 |
|---|---|---|---|---|---|---|
| B-001 | 2026-11-13 | 工具链 | JDK/Gradle 缺失；github.com 直连受阻导致 Temurin/Gradle 官方源下载 0 字节 | 环境 | **已解除（2026-11-14）** | JDK 21.0.13（Temurin，Azure CDN 下载）解压至 `D:\tools\jdk21\jdk-21.0.13+9`；Gradle 8.14.2（腾讯镜像）解压至 `D:\tools\gradle-8.14.2`。均验证 `java -version` / `gradle --version` 通过。注意：不在系统 PATH，调用时需注入 JAVA_HOME 与 PATH |
| B-002 | 2026-11-13 | 工具链 | Android SDK 缺失，Android 模块无法构建（影响 T-P1-09 / T-P2-11 / T-P6-10 / T-P7-02/03） | 环境 | 观察 | settings.gradle.kts 已条件包含 Android 模块；JVM 管线不受影响；进入首个 Android 任务前必须解决（choco 或直装 cmdline-tools） |
| B-003 | 2026-11-14 | P1 阶段门禁 | AC-01 / AC-02 为 E2E 判据，依赖 Android 客户端（B-002 → T-P1-09）与注册 / 登录 / 资料 / 关系 HTTP 路由（随 T-P2-09 契约登记）；P1 域层能力与 AC-19 / 30 / 38 已全过（见 progress P1 门禁记录） | 门禁 | 观察 | 复评时机：T-P2-09 完成（HTTP 路由就绪）后复评 AC-01 / 02 的 API 侧；Android 侧待 B-002 解除；不阻塞 P2 其余任务（两者互为依赖前置） |

# openchat 服务端容器镜像（T-P7-01 / AC-23）
#
# 「三端相同接口与迁移版本」的前提是**同一个构建产物**：本镜像不自行编译，
# 只装发布侧构建出的 server/jvm/build/libs/openchat-server.jar。
# 构建上下文是仓库根；先在发布侧构建 fat jar（三端同一份）：
#     gradle :server:jvm:jar          # Linux / Windows 构建机都产出同一个 jar
#     docker build -t openchat/server:local .
# 镜像内不编译任何源码，因此容器 / Linux / Windows 三端的接口面与迁移版本
# 由同一份 jar 决定，不存在「三份各自构建导致迁移版本漂移」的路径。
FROM eclipse-temurin:21-jre

# 运行期数据根目录（CFG-64）：容器内固定挂载点，宿主机路径由 compose 卷决定。
# 数据目录内不含密钥 —— 身份私钥单独挂到 /etc/openchat/identity-key.pem（CFG-04 / H23）。
ENV OCH_DATA_DIR=/var/lib/openchat/data

RUN groupadd --system --gid 1001 openchat \
 && useradd --system --uid 1001 --gid openchat --home-dir /var/lib/openchat --shell /usr/sbin/nologin openchat \
 && mkdir -p /var/lib/openchat/data /opt/openchat \
 && chown -R openchat:openchat /var/lib/openchat

COPY server/jvm/build/libs/openchat-server.jar /opt/openchat/openchat-server.jar
COPY deploy/container/healthcheck.sh /usr/local/bin/openchat-healthcheck.sh
RUN chmod 0555 /usr/local/bin/openchat-healthcheck.sh

USER openchat
WORKDIR /var/lib/openchat
EXPOSE 8080

# 健康检查复用**已登记**路由 GET /api/server/v1/metadata（auth: none），
# 不为部署方便新造任何诊断接口（白名单硬门禁）。
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD ["/usr/local/bin/openchat-healthcheck.sh"]

ENTRYPOINT ["java", "-jar", "/opt/openchat/openchat-server.jar"]

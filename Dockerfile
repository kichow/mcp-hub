# 前端阶段：用官方 Node 镜像构建后台页面，产物在 /src/hub-web/dist
FROM node:24-alpine AS web
WORKDIR /src/hub-web
COPY hub-web/package.json hub-web/package-lock.json ./
RUN npm ci
COPY hub-web/ ./
RUN npm run build

# 构建阶段：在镜像里用官方 Maven 打可执行 jar，不依赖宿主机的 JDK
FROM maven:3-eclipse-temurin-25 AS build
WORKDIR /src
COPY . .
# 前端产物放到 pom 约定的位置，随 jar 一起打包到 static/admin
COPY --from=web /src/hub-web/dist /src/hub-web/dist
# 缓存本地仓库，下载失败后重试不必从头来；网络不稳时多重试几次
RUN --mount=type=cache,target=/root/.m2 \
    mvn -q -B -DskipTests -Daether.connector.http.retryHandler.count=5 package
# 按 Spring Boot 的分层解包：第三方依赖、启动器、快照依赖、应用各自一层。本项目各模块（及前端产物）在应用层，
# 快照依赖层目前为空（没有第三方 SNAPSHOT 依赖）；只改代码时体积最大的依赖层不变，拉取和推送只传变化的层
RUN java -Djarmode=tools -jar hub-server/target/hub-server.jar extract --layers --launcher --destination /extracted

# 运行阶段：只带 JRE，以非 root 用户运行
FROM eclipse-temurin:25-jre
RUN groupadd --system --gid 10001 hub \
 && useradd --system --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin hub
WORKDIR /app
# 按变化频率从低到高逐层复制
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
# 用数字 ID：Kubernetes 的 runAsNonRoot 只认数字用户，不必解析 /etc/passwd
USER 10001:10001
EXPOSE 8080
# 健康检查只看 /actuator/health，无需令牌；JRE 镜像没有 curl，用 bash 的 /dev/tcp 发请求
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET /actuator/health HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3 && head -n1 <&3 | grep -q " 200"'

# 先经基础镜像的 /__cacert_entrypoint.sh：设置 USE_SYSTEM_CA_CERTS=1 并把证书挂到 /certificates 时导入自定义 CA，未设置时直接执行后面的命令。
# 堆上限按容器内存的 75% 计算，不按宿主机内存；小内存容器里 JVM 默认会选 Serial GC，这里固定用 G1；
# 内存耗尽时直接退出，由容器的重启策略拉起，不在半坏状态下继续服务
ENTRYPOINT ["/__cacert_entrypoint.sh", "java", "-XX:MaxRAMPercentage=75", "-XX:+UseG1GC", "-XX:+ExitOnOutOfMemoryError", "-Duser.timezone=UTC", "org.springframework.boot.loader.launch.JarLauncher"]

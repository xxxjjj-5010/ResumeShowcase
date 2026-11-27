# =============================================================================
# AgentHub 镜像：多阶段构建（前端 → 后端 → 运行时）
#
# 构建方式（**上下文必须是仓库根目录**，因为要同时拿到 agenthub/ 与 agenthub-web/）：
#   docker build -f agenthub/Dockerfile -t agenthub:1.0.0 .
#
# 为什么需要三个阶段，而不是"Maven 一把梭"：
#   agenthub-app/pom.xml 里的 maven-resources-plugin 只**拷** agenthub-web/dist，
#   刻意不在 Maven 里调 npm（理由见那段注释：Maven 离线、且要让"哪一层失败"一眼可见）。
#   于是镜像构建必须先把 dist 造出来 —— 把它放进独立的 node 阶段，
#   失败时构建日志会明确停在 "web" 这一阶段，而不是混在 Maven 的输出里。
# =============================================================================

# ---- 阶段 1：构建前端 --------------------------------------------------------
FROM node:22-alpine AS web
WORKDIR /web

# 先只拷 lock + package.json：源码改动不会让这层缓存失效，依赖装了就不用重装
COPY agenthub-web/package.json agenthub-web/package-lock.json ./
RUN npm ci --no-audit --no-fund

COPY agenthub-web/ ./
RUN npm run build


# ---- 阶段 2：构建后端 --------------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src

# 同上：先单独拷 pom，依赖层可以复用。多模块工程必须把四个 pom 都拷进来，
# 否则 mvn 会在解析 agenthub-app 的父 pom / 兄弟模块时直接失败。
COPY agenthub/pom.xml                             ./agenthub/pom.xml
COPY agenthub/agenthub-common/pom.xml             ./agenthub/agenthub-common/pom.xml
COPY agenthub/agenthub-core/pom.xml               ./agenthub/agenthub-core/pom.xml
COPY agenthub/agenthub-mcp/pom.xml                ./agenthub/agenthub-mcp/pom.xml
COPY agenthub/agenthub-app/pom.xml                ./agenthub/agenthub-app/pom.xml
# `|| true` 是刻意的：这一步只是在**预热**依赖缓存（让后面的 package 少下一遍），
# 它不是构建的正确性步骤。go-offline 会因为一些只在特定 profile 里才需要的插件
# 解析失败而整体报错 —— 那些插件这次构建根本用不到。让它能失败却不致命，
# 比让它把整个镜像构建卡死好；最坏情况只是下一层多下一次依赖。
RUN mvn -B -f agenthub/pom.xml -pl agenthub-app -am dependency:go-offline || true

COPY agenthub/ ./agenthub/
# dist 落在 pom 期望的位置：<repo>/agenthub-web/dist
COPY --from=web /web/dist ./agenthub-web/dist

# 跳过测试：测试在 CI / 本地 `mvn test` 里跑，镜像构建只负责产出可运行产物。
# 在镜像里跑测试会让"构建慢"和"测试挂了"两件事混在一起，且需要 H2 等测试期依赖。
RUN mvn -B -f agenthub/pom.xml -pl agenthub-app -am package -DskipTests


# ---- 阶段 3：运行时 ----------------------------------------------------------
FROM eclipse-temurin:21-jre AS runtime

# 不用 root 跑应用：容器逃逸的门槛与"进程权限"直接相关，这是零成本的加固。
RUN useradd --system --create-home --uid 10001 hub
WORKDIR /app

COPY --from=build /src/agenthub/agenthub-app/target/agenthub-app-*.jar /app/app.jar

USER hub
EXPOSE 8080

# MaxRAMPercentage 而不是写死 -Xmx：容器内存上限变了不需要改镜像。
# file.encoding 显式给 UTF-8：中文语料、日志与错误消息都依赖它。
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -Dfile.encoding=UTF-8"

# 用 sh -c 是为了让 $JAVA_OPTS 展开（exec 形式不会经过 shell）。
# exec java 保证 java 成为 1 号进程，docker stop 的 SIGTERM 能直接送到它手上 ——
# 少了这个 exec，信号会打到 sh 上，Spring 的优雅停机永远等不到。
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar \"$@\"", "--"]

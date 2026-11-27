# =============================================================================
# TradeHub 镜像：两阶段（后端 → 运行时）
#
# 构建方式（上下文是仓库根目录）：
#   docker build -f tradehub/Dockerfile -t tradehub:1.0.0 .
#
# 为什么这里没有 node 阶段：
#   TradeHub 前端是 Vue3 + Vite，构建产物**已经**提交在
#   tradehub-app/src/main/resources/static/ 下（前端在 Vite 里用 base:'./'，
#   产物是相对路径，可以直接被 Spring 同源托管）。所以镜像只需要 Maven。
#   与 AgentHub 的处理方式不同是刻意的：AgentHub 的 dist 由 Maven 在
#   process-resources 阶段拷入，而 TradeHub 的 dist 是源码的一部分 ——
#   两种方式都能做到"打开就有界面"，选择哪一种是各项目的既有约定，
#   统一它们反而会破坏其中一个的构建缓存。
# =============================================================================

# ---- 阶段 1：构建 ------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src

# 先只拷 pom：依赖层可复用，改一行 Java 代码不会重下依赖。
COPY tradehub/pom.xml                        ./tradehub/pom.xml
COPY tradehub/tradehub-common/pom.xml        ./tradehub/tradehub-common/pom.xml
COPY tradehub/tradehub-domain/pom.xml        ./tradehub/tradehub-domain/pom.xml
COPY tradehub/tradehub-app/pom.xml           ./tradehub/tradehub-app/pom.xml
# 同 agenthub/Dockerfile 里的说明：这是缓存预热，不是正确性步骤，
# 因此允许它失败（最坏情况只是下一层多下一次依赖）。
RUN mvn -B -f tradehub/pom.xml -pl tradehub-app -am dependency:go-offline || true

COPY tradehub/ ./tradehub/
RUN mvn -B -f tradehub/pom.xml -pl tradehub-app -am package -DskipTests


# ---- 阶段 2：运行时 ----------------------------------------------------------
FROM eclipse-temurin:21-jre AS runtime

RUN useradd --system --create-home --uid 10001 hub
WORKDIR /app

COPY --from=build /src/tradehub/tradehub-app/target/tradehub-app-*.jar /app/app.jar

USER hub
EXPOSE 8081

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -Dfile.encoding=UTF-8"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar \"$@\"", "--"]

# 多阶段构建：本机无需 Java，Maven 编译在镜像内完成
# 各服务用 --build-arg APP=xxx 指定要构建的模块

# ---------- Stage 1: build ----------
FROM docker.1ms.run/library/maven:3.9-eclipse-temurin-17 AS build
COPY maven-settings.xml /root/.m2/settings.xml
WORKDIR /build
COPY pom.xml ./
COPY eureka-server/pom.xml eureka-server/
COPY demo-service/pom.xml demo-service/
COPY mcp-gateway/pom.xml mcp-gateway/
COPY eureka-server/src eureka-server/src
COPY demo-service/src demo-service/src
COPY mcp-gateway/src mcp-gateway/src
ARG APP=mcp-gateway
# 首次构建偶发依赖下载中断时自动重试一次
RUN mvn -q -DskipTests -Dmaven.wagon.http.retryHandler.count=3 -pl ${APP} -am package \
    || mvn -q -DskipTests -Dmaven.wagon.http.retryHandler.count=3 -pl ${APP} -am package

# ---------- Stage 2: runtime ----------
FROM docker.1ms.run/library/eclipse-temurin:17-jre-jammy
WORKDIR /app
ARG APP=mcp-gateway
COPY --from=build /build/${APP}/target/${APP}-0.1.0-SNAPSHOT.jar app.jar
EXPOSE 8080 8081 8761
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

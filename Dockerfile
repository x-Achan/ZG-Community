# 多阶段构建：Maven 编译 → JRE 运行
# 阶段 1 用 JDK 21 编译（pom 里 java.version=17，字节码目标仍是 17，兼容）
FROM maven:3.9.9-eclipse-temurin-21 AS builder

WORKDIR /build

# 先只拷贝 pom.xml，让依赖下载单独成层 —— 改业务代码时不会重新拉整个仓库
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q clean package -DskipTests

# ============================================================
FROM eclipse-temurin:21-jre-jammy

WORKDIR /app

# 时区与应用日志目录
ENV TZ=Asia/Shanghai
RUN ln -snf /usr/share/zoneinfo/$TZ /etc/localtime && echo $TZ > /etc/timezone

COPY --from=builder /build/target/zhiguang-0.0.1-SNAPSHOT.jar /app/app.jar

# 默认 8080，compose 里可用 SERVER_PORT 覆盖
EXPOSE 8080

ENTRYPOINT ["java", \
  "-XX:+UseContainerSupport", \
  "-XX:MaxRAMPercentage=75.0", \
  "-Djava.security.egd=file:/dev/./urandom", \
  "-jar", "/app/app.jar"]

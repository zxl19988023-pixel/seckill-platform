# syntax=docker/dockerfile:1
# One Dockerfile builds both Spring Boot applications:
#   docker build --build-arg MODULE=seckill-api -t seckill-api .
#   docker build --build-arg MODULE=seckill-worker -t seckill-worker .

FROM maven:3.9.6-eclipse-temurin-17 AS build
WORKDIR /workspace
ARG MODULE
# Resolve dependencies in a separate layer so source-only changes rebuild quickly.
COPY pom.xml ./
COPY seckill-common/pom.xml seckill-common/
COPY seckill-core/pom.xml seckill-core/
COPY seckill-api/pom.xml seckill-api/
COPY seckill-worker/pom.xml seckill-worker/
RUN mvn -B -ntp -pl "${MODULE}" -am -DskipTests dependency:go-offline || true
COPY seckill-common/src seckill-common/src
COPY seckill-core/src seckill-core/src
COPY seckill-api/src seckill-api/src
COPY seckill-worker/src seckill-worker/src
RUN mvn -B -ntp -pl "${MODULE}" -am -DskipTests package

FROM eclipse-temurin:17-jre-jammy AS runtime
ARG MODULE
ENV TZ=Asia/Shanghai \
    MODULE=${MODULE} \
    JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC -Djava.security.egd=file:/dev/urandom"
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl tzdata \
    && rm -rf /var/lib/apt/lists/* \
    && ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo Asia/Shanghai > /etc/timezone \
    && groupadd --system app \
    && useradd --system --gid app --home-dir /app --shell /usr/sbin/nologin app
WORKDIR /app
COPY --from=build /workspace/${MODULE}/target/${MODULE}-*.jar /app/app.jar
RUN chown -R app:app /app
USER app
EXPOSE 8080 8081
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]

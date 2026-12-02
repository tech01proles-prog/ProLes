# syntax=docker/dockerfile:1.7

# ═══════════════════════════════════════════════════════
# STAGE 1: Build Backend (Gradle)
# ═══════════════════════════════════════════════════════
FROM gradle:8.8-jdk21 AS builder
WORKDIR /app

COPY gradle.properties /home/gradle/.gradle/gradle.properties
COPY build.gradle.kts settings.gradle.kts ./

COPY src ./src
COPY serviceAccountKey.json /app/serviceAccountKey.json

# Keep Gradle dependencies, task history and Kotlin compiler outputs between
# Docker builds. This allows Kotlin incremental compilation after source edits.
# The resulting fat JAR is copied outside /app/build because cache mounts are
# not included in the image layer.
RUN --mount=type=cache,id=proles-gradle-caches,target=/home/gradle/.gradle/caches,uid=1000,gid=1000,sharing=locked \
    --mount=type=cache,id=proles-gradle-wrapper,target=/home/gradle/.gradle/wrapper,uid=1000,gid=1000,sharing=locked \
    --mount=type=cache,id=proles-server-build,target=/app/build,uid=1000,gid=1000,sharing=locked \
    --mount=type=cache,id=proles-server-gradle,target=/app/.gradle,uid=1000,gid=1000,sharing=locked \
    gradle buildFatJar --no-daemon --console=plain \
        -Dorg.gradle.daemon=false \
        -Dorg.gradle.parallel=false \
        -Dorg.gradle.workers.max=1 \
        -Dorg.gradle.jvmargs="-Xmx1500m -XX:MaxMetaspaceSize=384m" \
    && mkdir -p /app/artifacts \
    && cp /app/build/libs/*-all.jar /app/artifacts/app.jar

# ═══════════════════════════════════════════════════════
# STAGE 2: Production Runtime
# ═══════════════════════════════════════════════════════
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

COPY --from=builder /app/artifacts/app.jar app.jar
COPY --from=builder /app/serviceAccountKey.json /app/serviceAccountKey.json

# Copy the prebuilt frontend
COPY dist /app/web-client/dist

RUN apk add --no-cache curl

EXPOSE 8080

ENV JAVA_OPTS="-Xmx1g -XX:MaxMetaspaceSize=512m -XX:+UseG1GC"

HEALTHCHECK --interval=10s --timeout=5s --start-period=40s --retries=3 \
    CMD curl -f http://localhost:8080/health || exit 1

ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar app.jar"]

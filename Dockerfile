# Copyright 2026 AI Kit LLC. Apache-2.0.
# Multi-stage non-root image for dry-run oss-maintainer-agent Cloud Run Jobs (JDK 21).

FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /src

COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline

COPY src ./src
RUN mvn -B -ntp -DskipTests package dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=target/libs

FROM eclipse-temurin:21-jre-alpine AS runtime
RUN addgroup -g 10001 -S osm && adduser -u 10001 -S osm -G osm

WORKDIR /app
COPY --from=build --chown=10001:10001 /src/target/oss-maintainer-agent-*.jar /app/app.jar
COPY --from=build --chown=10001:10001 /src/target/libs /app/libs

USER 10001:10001

ENV OSM_KILL_FILE=/tmp/.osm-kill \
    OSM_MAX_REQUESTS_PER_MINUTE=15 \
    OSM_RATE_LIMIT_MAX_WAIT_SECONDS=60 \
    OSM_MAX_LLM_CALLS_PER_DAY=100 \
    OSM_TRIAGE_LIMIT=100 \
    OSM_FORK_PR_LIMIT=100 \
    OSM_OUTPUT_FORMAT=markdown \
    OSM_LLM_MODE=auto \
    OSM_LLM_PROVIDERS=gemini,vertex,openrouter,nvidia,groq \
    OSM_GEMINI_MODEL=gemini-3.5-flash-lite

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-cp", "/app/app.jar:/app/libs/*", "net.aikit.ossmaintainer.cli.OssMaintainerCli"]

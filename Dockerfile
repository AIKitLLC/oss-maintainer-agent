# Copyright 2026 AI Kit LLC. Apache-2.0.
# Multi-stage non-root image for oss-maintainer-agent Cloud Run Jobs (JDK 21),
# dogfooding the pinned AIKitLLC/embabel-agent fork build directly.

ARG EMBABEL_FORK_SHA=d0c5cbc5e628145374133a29b5665eed4b3a04b9

FROM maven:3.9.9-eclipse-temurin-21 AS fork-embabel
ARG EMBABEL_FORK_SHA
WORKDIR /fork-build
COPY scripts/install-fork-embabel.sh ./scripts/install-fork-embabel.sh
RUN chmod +x ./scripts/install-fork-embabel.sh \
    && EMBABEL_FORK_SHA="${EMBABEL_FORK_SHA}" ./scripts/install-fork-embabel.sh

FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY --from=fork-embabel /root/.m2 /root/.m2

COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline

COPY src ./src
RUN mvn -B -ntp -DskipTests package dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=target/libs

FROM eclipse-temurin:21-jre-alpine AS runtime
ARG EMBABEL_FORK_SHA
RUN addgroup -g 10001 -S osm && adduser -u 10001 -S osm -G osm

WORKDIR /app
COPY --from=build --chown=10001:10001 /src/target/oss-maintainer-agent-*.jar /app/app.jar
COPY --from=build --chown=10001:10001 /src/target/libs /app/libs

USER 10001:10001

ENV OSM_KILL_FILE=/tmp/.osm-kill \
    OSM_EMBABEL_FORK_SHA=${EMBABEL_FORK_SHA} \
    OSM_MAX_REQUESTS_PER_MINUTE=20 \
    OSM_RATE_LIMIT_MAX_WAIT_SECONDS=60 \
    OSM_MAX_LLM_CALLS_PER_DAY=100 \
    OSM_TRIAGE_LIMIT=100 \
    OSM_FORK_PR_LIMIT=100 \
    OSM_OUTPUT_FORMAT=markdown \
    OSM_LLM_MODE=auto \
    OSM_LLM_PROVIDERS=gemini,vertex,openrouter,nvidia,groq \
    OSM_GEMINI_MODEL=gemini-3.5-flash-lite

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-cp", "/app/app.jar:/app/libs/*", "net.aikit.ossmaintainer.cli.OssMaintainerCli"]

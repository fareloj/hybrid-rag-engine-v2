# syntax=docker/dockerfile:1.7
FROM maven:3.10.2-eclipse-temurin-27 AS builder

ARG TARGETARCH

WORKDIR /app

COPY pom.xml mvn-retry.sh ./
RUN --mount=type=cache,id=m2-${TARGETARCH},target=/root/.m2 sh ./mvn-retry.sh -q dependency:go-offline

COPY src ./src
RUN --mount=type=cache,id=m2-${TARGETARCH},target=/root/.m2 sh ./mvn-retry.sh -q package -DskipTests

FROM eclipse-temurin:21-jre-alpine

ARG RAGV2_VERSION=0.2.0
ARG RAGV2_SOURCE_URL=https://github.com/fareloj/hybrid-rag-engine-v2

LABEL org.opencontainers.image.title="hybrid-rag-engine-v2-gateway-java" \
      org.opencontainers.image.description="Hybrid RAG Engine v2 Java gateway: REST API, web UI, orchestration and H2 metadata (Spring Boot)" \
      org.opencontainers.image.source="${RAGV2_SOURCE_URL}" \
      org.opencontainers.image.version="${RAGV2_VERSION}" \
      org.opencontainers.image.licenses="MIT"

RUN apk add --no-cache curl \
    && addgroup -g 10001 -S ragv2 \
    && adduser -u 10001 -S -D -H -G ragv2 -h /app -s /sbin/nologin ragv2 \
    && mkdir -p /app /data \
    && chown -R 10001:10001 /app /data
WORKDIR /app

COPY --from=builder --chown=10001:10001 /app/target/gateway-java-0.2.0.jar /app/app.jar

ENV PORT=8080
ENV GATEWAY_DB_URL=jdbc:h2:file:/data/gateway;AUTO_SERVER=TRUE
EXPOSE 8080

USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

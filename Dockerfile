# ── Stage 1: Build ──
FROM maven:3.9.6-eclipse-temurin-21 AS builder
WORKDIR /app

# Throttle concurrent downloads and retry transient HTTP 429/503 responses
# from Maven Central while preserving full artifact resolution and checksum verification.
ENV MAVEN_ARGS="-B -q -Dmaven.artifact.threads=2 -Daether.transport.http.retryHandler.count=5 -Daether.transport.http.retryHandler.interval=5000 -Daether.transport.http.retryHandler.intervalMax=30000 -Daether.transport.http.retryHandler.serviceUnavailable=429,503"

# Pre-resolve dependencies into a shared BuildKit Maven repository cache
COPY pom.xml .
RUN --mount=type=cache,id=society-m2,target=/root/.m2 \
    for attempt in 1 2 3; do \
      mvn dependency:resolve-plugins dependency:resolve && break; \
      if [ "$attempt" -eq 3 ]; then exit 1; fi; \
      echo "Maven dependency resolution failed (attempt $attempt/3); retrying after backoff..."; \
      sleep $((attempt * 15)); \
    done

# Copy source and build executable JAR reusing the cached Maven repository
COPY src ./src
RUN --mount=type=cache,id=society-m2,target=/root/.m2 \
    for attempt in 1 2 3; do \
      mvn clean package -DskipTests && break; \
      if [ "$attempt" -eq 3 ]; then exit 1; fi; \
      echo "Maven package failed (attempt $attempt/3); retrying after backoff..."; \
      sleep $((attempt * 15)); \
    done

# ── Stage 2: Runtime ──
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# Add unprivileged system user and group with explicit numeric IDs
RUN addgroup -S -g 1001 spring && adduser -S -u 1001 -G spring spring

# Copy prebuilt jar with correct ownership
COPY --from=builder --chown=1001:1001 /app/target/*.jar app.jar

USER 1001:1001

# Expose container port
EXPOSE 8080

# Default server port (omit PORT so callers overriding SERVER_PORT take effect;
# orchestrators injecting PORT still take precedence via application-prod.yml)
ENV SERVER_PORT=8080 \
    SPRING_PROFILES_ACTIVE=prod

# Container liveness health check against Spring Boot Actuator
# Uses liveness (not combined health/readiness) to avoid restart loops during transient dependency outages
HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
  CMD wget --no-verbose --tries=1 --spider "http://127.0.0.1:${PORT:-${SERVER_PORT:-8080}}/actuator/health/liveness" || exit 1

# Production JVM container flags (fail-fast on OOM to trigger orchestrator restart)
ENTRYPOINT ["java", \
    "-XX:+UseContainerSupport", \
    "-XX:MaxRAMPercentage=75.0", \
    "-XX:InitialRAMPercentage=50.0", \
    "-XX:+ExitOnOutOfMemoryError", \
    "-Djava.security.egd=file:/dev/./urandom", \
    "-jar", "app.jar"]

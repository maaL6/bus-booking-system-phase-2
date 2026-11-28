# Stage 1: Build the gateway
FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /app

# Resolve dependencies first so this layer is cached until pom.xml changes.
COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline

COPY src ./src
RUN mvn -B -ntp -DskipTests package

# Stage 2: Run the gateway
FROM eclipse-temurin:21-jre

WORKDIR /app

# World-readable jar; the gateway does not write under /app (temp files go to /tmp).
COPY --from=build /app/target/*.jar app.jar

# Run as an unprivileged user.
USER 10001

# Edge port. Actuator (health only) listens on the management port 8081, which is not published.
EXPOSE 8080

HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=5 \
  CMD curl -fsS http://localhost:8081/actuator/health/liveness || exit 1

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]

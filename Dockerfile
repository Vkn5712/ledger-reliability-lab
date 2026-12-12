# syntax=docker/dockerfile:1

# Build stage: compile and package with Gradle; dependencies are cached between builds.
FROM gradle:9.9.4-jdk21-alpine AS build
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts ./
COPY src ./src
RUN --mount=type=cache,target=/home/gradle/.gradle/caches \
    gradle --no-daemon --quiet installDist -x test

# Runtime stage: JRE only, non-root user, no build tools.
FROM eclipse-temurin:21.0.13.1_2-jre-alpine
RUN addgroup -S -g 10001 ledger && adduser -S -u 10001 -G ledger -H ledger
COPY --from=build /src/build/install/ledger /app
USER 10001:10001
EXPOSE 8080
# The start script execs java, so java is PID 1 and gets SIGTERM directly for a graceful stop.
ENTRYPOINT ["/app/bin/ledger"]

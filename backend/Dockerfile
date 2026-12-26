FROM eclipse-temurin:21-jdk-jammy@sha256:b2711c65970c1227197c29c46e669bfdbb137524e9da0e664703a140ec25a040 AS build
# The wrapper checksum pins the ZIP. Without unzip it downloads a tarball.
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
RUN apk --no-cache upgrade busybox busybox-binsh ssl_client libcrypto3 libssl3 openssl sqlite-libs
WORKDIR /app
COPY --from=build /src/target/*.jar app.jar
USER 10001:10001
HEALTHCHECK --interval=10s --timeout=5s --start-period=90s --retries=5 CMD wget -qO- http://127.0.0.1:${HEALTH_PORT:-8080}/actuator/health || exit 1
ENTRYPOINT ["java","-XX:ActiveProcessorCount=2","-Xmx192m","-XX:+UseSerialGC","-jar","app.jar"]

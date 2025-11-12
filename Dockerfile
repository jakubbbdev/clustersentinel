FROM gradle:8.10.0-jdk21-alpine AS build
WORKDIR /workspace

COPY gradlew ./
COPY gradle ./gradle
COPY settings.gradle.kts ./
COPY gradle.properties ./
COPY app ./app

RUN chmod +x ./gradlew && ./gradlew :app:installDist --no-daemon

FROM eclipse-temurin:21-jre-alpine
WORKDIR /opt/app

COPY --from=build /workspace/app/build/install/cluster-sentinel/ ./

ENTRYPOINT ["./bin/cluster-sentinel"]


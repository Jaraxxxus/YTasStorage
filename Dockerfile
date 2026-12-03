FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src/ src/
RUN mvn --batch-mode --no-transfer-progress package

FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg openjdk-17-jre-headless \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /build/target/ytasstorage-1.0-SNAPSHOT.jar /opt/ytasstorage/ytasstorage.jar
WORKDIR /data
USER 1000:1000
ENTRYPOINT ["java", "-jar", "/opt/ytasstorage/ytasstorage.jar"]

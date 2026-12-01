# Build only the root Ktor backend. Dockerfile COPY commands intentionally do
# not include androidApp/.
FROM eclipse-temurin:17-jdk-jammy AS build

WORKDIR /workspace

COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle/ ./gradle/
COPY src/ ./src/

RUN chmod +x ./gradlew \
    && ./gradlew --no-daemon installDist -x test

FROM eclipse-temurin:17-jre-jammy AS runtime

WORKDIR /app

RUN groupadd --system app \
    && useradd --system --gid app --home-dir /app app

COPY --from=build --chown=app:app \
    /workspace/build/install/kotlin-mongodb-backend/ ./

ENV PORT=10000
EXPOSE 10000

USER app

ENTRYPOINT ["/app/bin/kotlin-mongodb-backend"]

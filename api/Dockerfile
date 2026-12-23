# Build context is the repository root:  docker build -f api/Dockerfile .
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew gradle.properties settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY shared-model/build.gradle.kts shared-model/
COPY api/build.gradle.kts api/
RUN ./gradlew --no-daemon --console=plain :api:dependencies > /dev/null 2>&1 || true
COPY shared-model shared-model
COPY ml-worker/templates ml-worker/templates
COPY api api
RUN ./gradlew --no-daemon --console=plain :api:bootJar -x test

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --no-create-home bocw
WORKDIR /app
COPY --from=build /src/api/build/libs/bocw-api.jar app.jar
USER 10001
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=15s --timeout=3s --start-period=40s --retries=5 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET /actuator/health HTTP/1.0\r\n\r\n" >&3 && grep -q "\"UP\"" <&3' || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

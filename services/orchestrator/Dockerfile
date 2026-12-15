# FraudFort orchestrator. Build the jar first (no network needed inside the image build):
#   (cd services/orchestrator && ./gradlew bootJar)
#   docker compose --profile stack build orchestrator
FROM eclipse-temurin:21-jre

RUN useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin orchestrator
WORKDIR /app
COPY build/libs/orchestrator.jar /app/orchestrator.jar
USER 10001:10001

EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/orchestrator.jar"]

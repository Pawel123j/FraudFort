plugins {
    java
    id("org.springframework.boot") version "4.0.11"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "io.fraudfort"
version = "0.0.1-SNAPSHOT"
description = "FraudFort orchestrator - Spring Boot service"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    constraints {
        // Transitive through kafka-clients; remove once the Spring Boot BOM or Kafka catches up.
        implementation("at.yawk.lz4:lz4-java:1.16.0") { because("CVE-2026-106451") }
        implementation("org.xerial.snappy:snappy-java:1.1.10.13") { because("CVE-2026-93451, CVE-2026-108106") }
    }
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    // FF-01: OAuth2 resource server (JWT) — uwierzytelnienie i autoryzacja API transakcji.
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    // Spring Boot 4 przeniósł autokonfigurację RestClient.Builder do osobnego modułu;
    // bez niego kontekst nie startuje (ScoringClientConfig wstrzykuje RestClient.Builder).
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    // Stage 4: transactions also arrive as events on a Kafka topic (synthetic generator).
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    // Prometheus format for /actuator/prometheus (decision counters, scoring latency).
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    // Spring Boot 4.0.11 manages testcontainers.version (2.0.5) but the
    // dependency-management plugin doesn't propagate it to the individual
    // modules, so import the Testcontainers BOM explicitly at the same version.
    // Testcontainers 2.0 also renamed every module with a "testcontainers-" prefix.
    testImplementation(platform("org.testcontainers:testcontainers-bom:2.0.5"))
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-kafka")
    testImplementation("org.springframework.boot:spring-boot-starter-kafka-test")
    testImplementation("org.awaitility:awaitility")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// Only the executable Spring Boot jar: the Dockerfile copies build/libs/orchestrator.jar.
tasks.named<Jar>("jar") {
    enabled = false
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "orchestrator.jar"
}

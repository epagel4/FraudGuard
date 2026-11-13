plugins {
    id("fraudguard.spring-boot-conventions")
    id("fraudguard.jmh-conventions")
}

dependencies {
    implementation(project(":contracts"))
    implementation(project(":rules-engine"))
    implementation("org.apache.kafka:kafka-clients")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.lettuce:lettuce-core")
    implementation("com.github.ben-manes.caffeine:caffeine")
    // regras versionadas (Fase 9); o caminho de decisão não depende do banco
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.services) // health e reflection (grpcurl, k6)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:kafka")
    testImplementation("org.testcontainers:postgresql")
    testImplementation("org.testcontainers:junit-jupiter")
}


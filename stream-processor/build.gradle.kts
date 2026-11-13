plugins {
    id("fraudguard.spring-boot-conventions")
}

dependencies {
    implementation(project(":contracts"))
    implementation("org.apache.kafka:kafka-streams")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-web") // actuator/prometheus
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.lettuce:lettuce-core")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.apache.kafka:kafka-streams-test-utils")
    testImplementation("org.testcontainers:kafka")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation(libs.jqwik)
}

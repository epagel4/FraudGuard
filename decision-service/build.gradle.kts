plugins {
    id("fraudguard.spring-boot-conventions")
    id("fraudguard.protobuf-conventions")
    id("fraudguard.jmh-conventions")
}

dependencies {
    implementation(project(":rules-engine"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.lettuce:lettuce-core")
    implementation("com.github.ben-manes.caffeine:caffeine")

    implementation(platform(libs.grpc.bom))
    implementation(libs.grpc.netty.shaded)
    implementation(libs.grpc.protobuf)
    implementation(libs.grpc.stub)
    implementation(libs.grpc.services) // health e reflection (grpcurl, k6)
    implementation(libs.protobuf.java)
    compileOnly(libs.tomcat.annotations)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(platform(libs.grpc.bom))
    testImplementation("org.testcontainers:junit-jupiter")
}


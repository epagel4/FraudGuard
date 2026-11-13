plugins {
    id("fraudguard.java-conventions")
    application
}

dependencies {
    implementation(project(":contracts"))
    implementation("org.apache.kafka:kafka-clients")
    implementation(libs.grpc.netty.shaded)
    runtimeOnly("org.slf4j:slf4j-simple")
}

application {
    mainClass = "dev.fraudguard.generator.Main"
    applicationDefaultJvmArgs = listOf("-Dorg.slf4j.simpleLogger.defaultLogLevel=warn")
}

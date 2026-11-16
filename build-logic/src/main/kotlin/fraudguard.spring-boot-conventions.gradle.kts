plugins {
    id("fraudguard.java-conventions")
    id("org.springframework.boot")
}

dependencies {
    // Observabilidade na plataforma (PlatformOps): métricas Prometheus e traces OTLP. Inertes sem endpoint configurado.
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
}

// Só o jar executável.
tasks.jar { enabled = false }

plugins {
    id("fraudguard.java-conventions")
    id("fraudguard.protobuf-conventions")
}

// Contratos compartilhados: a API síncrona (gRPC) e os eventos dos tópicos Kafka.
dependencies {
    api(platform(libs.grpc.bom))
    api(libs.protobuf.java)
    api(libs.grpc.protobuf)
    api(libs.grpc.stub)
    compileOnly(libs.tomcat.annotations)
}

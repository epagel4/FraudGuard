// protoc + gerador gRPC; versões vêm do catálogo (gradle/libs.versions.toml)
plugins { id("com.google.protobuf") }

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:${catalog.findVersion("protobuf").get()}" }
    plugins {
        create("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:${catalog.findVersion("grpc").get()}" }
    }
    generateProtoTasks { all().configureEach { plugins { create("grpc") } } }
}

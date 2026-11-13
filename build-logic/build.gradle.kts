plugins { `kotlin-dsl` }

dependencies {
    implementation(libs.spring.boot.gradle.plugin)
    implementation(libs.spotless.gradle.plugin)
    implementation(libs.protobuf.gradle.plugin)
    implementation(libs.jmh.gradle.plugin)
}

import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    `java-library`
    id("com.diffplug.spotless")
}

group = "dev.fraudguard"

java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }

dependencies {
    // Só restrições de versão (Jackson etc.); nenhum jar do Spring entra em módulos puros.
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))
    testImplementation(platform(SpringBootPlugin.BOM_COORDINATES))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:unchecked,deprecation"))
}

tasks.withType<Test>().configureEach {
    // jqwik e JUnit Jupiter na mesma plataforma
    useJUnitPlatform { includeEngines("junit-jupiter", "jqwik") }
    systemProperty("fraudguard.repoRoot", rootDir.absolutePath)
}

spotless {
    java {
        target("src/**/*.java")
        googleJavaFormat()
        removeUnusedImports()
    }
}

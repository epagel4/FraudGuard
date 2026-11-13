// JMH reproduzível com um comando: ./gradlew :<módulo>:jmh  (resultados em build/results/jmh)
plugins { id("me.champeau.jmh") }

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

jmh {
    jmhVersion = catalog.findVersion("jmh").get().requiredVersion
    resultFormat = "JSON"
    // filtro opcional: -Pjmh.includes=RedisFetch
    providers.gradleProperty("jmh.includes").orNull?.let { includes = listOf(it) }
    providers.gradleProperty("jmh.prof").orNull?.let { profilers = listOf(it) }
    providers.gradleProperty("jmh.threads").orNull?.let { threads = it.toInt() }
    // ex.: -Pjmh.jvmArgs=-Dredis.uri=redis://localhost:6380
    providers.gradleProperty("jmh.jvmArgs").orNull?.let { jvmArgsAppend = listOf(it) }
}

plugins { id("fraudguard.java-conventions") }

// Motor de regras puro: só Jackson (para ler o JSON das regras). Sem Spring, sem I/O.
dependencies {
    api("com.fasterxml.jackson.core:jackson-databind")
    testImplementation(libs.jqwik)
}

pluginManagement { includeBuild("build-logic") }

dependencyResolutionManagement { repositories { mavenCentral() } }

rootProject.name = "fraudguard"

include("rules-engine", "decision-service")

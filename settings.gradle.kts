pluginManagement { includeBuild("build-logic") }

dependencyResolutionManagement { repositories { mavenCentral() } }

rootProject.name = "fraudguard"

include("contracts", "rules-engine", "decision-service", "stream-processor", "traffic-generator")

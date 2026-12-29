pluginManagement {
    repositories { mavenCentral() }
}

dependencyResolutionManagement {
    repositories { mavenCentral() }
}

rootProject.name = "sqala-kotlin"
include("plugin", "runtime", "jdbc", "examples")

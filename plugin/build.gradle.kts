plugins {
    kotlin("jvm")
}

// The standalone compiler plugin and the runtime use the same SQL rules.
kotlin.sourceSets.main { kotlin.srcDir(rootProject.file("semantics/src/main/kotlin")) }

dependencies {
    compileOnly(kotlin("compiler-embeddable"))
}

// IDEA only loads third-party K2 plugins that declare a compatible IDE build.
tasks.jar {
    manifest.attributes(
        "Kotlin-Compiler-Plugin-Since-Build" to "263",
        "Kotlin-Compiler-Plugin-Until-Build" to "263.*",
    )
}

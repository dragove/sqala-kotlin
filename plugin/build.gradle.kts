plugins {
    kotlin("jvm")
}

// The standalone compiler plugin and the runtime use the same SQL rules.
kotlin.sourceSets.main { kotlin.srcDir(rootProject.file("semantics/src/main/kotlin")) }

dependencies {
    compileOnly(kotlin("compiler-embeddable"))
}

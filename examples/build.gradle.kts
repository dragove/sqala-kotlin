import java.io.ByteArrayOutputStream

plugins {
    kotlin("jvm")
    application
}

val sqalaPlugin = configurations.create("sqalaPlugin")
configurations.named("kotlinCompilerPluginClasspathMain") { extendsFrom(sqalaPlugin) }

dependencies {
    implementation(project(":jdbc"))
    runtimeOnly("org.xerial:sqlite-jdbc:3.53.1.0")

    // KGP supplies -Xplugin and tracks the plugin JAR as a compileKotlin input.
    sqalaPlugin(project(":plugin")) {
        isTransitive = false
    }
}

application {
    mainClass.set("demo.MainKt")
}

// Verify the generated IR as well as the SQL results.
kotlin.compilerOptions.freeCompilerArgs.add("-Xverify-ir=error")

// Compile a deliberately invalid file separately. A random compilation failure is not a pass.
val checkDiagnostics = tasks.register<JavaExec>("checkDiagnostics") {
    val dsl = configurations.compileClasspath.get()
    val invalid = file("src/invalid/Invalid.kt")
    val output = layout.buildDirectory.dir("invalid")
    val log = ByteArrayOutputStream()
    dependsOn(dsl, sqalaPlugin)
    classpath = configurations.getByName("kotlinCompilerClasspath")
    mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
    isIgnoreExitValue = true
    errorOutput = log
    doFirst {
        args("-no-stdlib", "-no-reflect", "-classpath", dsl.asPath, "-Xplugin=" + sqalaPlugin.singleFile,
             "-d", output.get().asFile, invalid)
    }
    doLast {
        val errors = log.toString()
        val expected = listOf("Aggregate count is not allowed", "Nested aggregate max",
            "Unsupported row expression", "Use desc only in sortBy", "Row reference escaped")
        check(executionResult.get().exitValue == 1 && expected.all { "sqala: $it" in errors }) { errors }
        logger.lifecycle("Verified " + expected.size + " expected sqala compiler errors")
    }
}

tasks.check { dependsOn(tasks.run, checkDiagnostics) }

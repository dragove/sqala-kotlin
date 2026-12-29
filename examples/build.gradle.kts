import java.io.ByteArrayOutputStream

plugins {
    kotlin("jvm")
    application
}

val sqalaPlugin = configurations.create("sqalaPlugin")
configurations.named("kotlinCompilerPluginClasspathMain") { extendsFrom(sqalaPlugin) }
configurations.named("kotlinCompilerPluginClasspathTest") { extendsFrom(sqalaPlugin) }

dependencies {
    implementation(project(":jdbc"))
    runtimeOnly("org.xerial:sqlite-jdbc:3.53.1.0")

    testImplementation(kotlin("test-junit"))
    testImplementation("io.zonky.test:embedded-postgres:2.2.3") {
        exclude(group = "io.zonky.test.postgres")
    }
    val os = System.getProperty("os.name").lowercase().let {
        when {
            it.startsWith("mac") -> "darwin"
            it.startsWith("windows") -> "windows"
            else -> "linux"
        }
    }
    val arch = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64v8" else "amd64"
    testRuntimeOnly("io.zonky.test.postgres:embedded-postgres-binaries-$os-$arch:18.7.0")

    // KGP supplies -Xplugin and tracks the plugin JAR as a compileKotlin input.
    sqalaPlugin(project(":plugin")) {
        isTransitive = false
    }
}

application {
    mainClass.set("demo.MainKt")
}

// Verify the generated IR as well as the SQL results.
kotlin.compilerOptions.freeCompilerArgs.addAll("-Xverify-ir=error", "-Xwarning-level=NOTHING_TO_INLINE:error")

// A FIR error prevents IR generation. Compile the suites separately and pin the
// diagnostic kind as well as the file, token and message in each one.
fun diagnostics(task: String, suite: String, prefix: String, withPlugin: Boolean = true) = tasks.register<JavaExec>(task) {
    val dsl = configurations.compileClasspath.get()
    val invalid = file("src/$suite")
    val output = layout.buildDirectory.dir(suite)
    val log = ByteArrayOutputStream()
    dependsOn(dsl)
    if (withPlugin) dependsOn(sqalaPlugin)
    classpath = configurations.getByName("kotlinCompilerClasspath")
    mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
    isIgnoreExitValue = true
    errorOutput = log
    doFirst {
        args("-no-stdlib", "-no-reflect", "-Xrender-internal-diagnostic-names", "-Xreport-all-warnings",
             "-classpath", dsl.asPath, "-d", output.get().asFile)
        if (withPlugin) args("-Xplugin=" + sqalaPlugin.singleFile)
        args(invalid)
    }
    doLast {
        val errors = log.toString()
        // Each marker pins a message prefix to the offending token, not just the file.
        val marker = Regex("// (error|warning)@([0-9]+): (.+)")
        val expected = invalid.listFiles()!!.flatMap { source ->
            source.readLines().mapIndexedNotNull { line, code ->
                marker.find(code)?.destructured?.let { (severity, column, message) ->
                    val diagnostic = if (severity == "warning") "[$message]" else "$prefix $message"
                    "${source.name}:${line + 1}:$column: $severity: $diagnostic"
                }
            }
        }
        val missing = expected.filterNot { it in errors }
        check(executionResult.get().exitValue == 1 && expected.isNotEmpty() && missing.isEmpty() &&
            errors.lineSequence().count { ": error:" in it || ": warning: [NOTHING_TO_INLINE]" in it } == expected.size) {
            "Missing diagnostics: " + missing.joinToString("\n") + "\nCompiler output:\n" + errors
        }
        logger.lifecycle("Verified ${expected.size} $suite diagnostics including file, line and column")
    }
}

val checkIr = diagnostics("checkIrDiagnostics", "invalid", "sqala:")
val checkFir = diagnostics("checkFirDiagnostics", "invalidFir", "[SQALA_COMPILE_TIME_ONLY] sqala:")
val checkWithoutPlugin = diagnostics("checkWithoutPlugin", "withoutPlugin", "[OPT_IN_USAGE_ERROR]", withPlugin = false)
val checkDiagnostics = tasks.register("checkDiagnostics") { dependsOn(checkIr, checkFir, checkWithoutPlugin) }
tasks.check { dependsOn(tasks.run, checkDiagnostics) }

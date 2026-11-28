plugins { id("axiom.java-test") }

// Only Axiom modules are under test. The load generator is the JDK HttpClient on virtual threads,
// so there are no third-party benchmark dependencies and no verification metadata to change.
dependencies {
    implementation(project(":axiom-core"))
    implementation(project(":axiom-server"))
    implementation(project(":axiom-http"))
    // The routed JSON variant uses the real codec discovered as a service, as applications do.
    runtimeOnly(project(":axiom-json"))
    testImplementation(project(":axiom-test"))
}

// `check` compiles and tests the harness; it never starts a listener or runs timing. Both timing
// tasks below are explicit and are not wired into any aggregate task.
val benchmarkOutputDir = providers.gradleProperty("benchmarkOutputDir")
val benchmarkUrl = providers.gradleProperty("benchmarkUrl")
val benchmarkPort = providers.gradleProperty("benchmarkPort")
val benchmarkRate = providers.gradleProperty("benchmarkRate")
val benchmarkConnections = providers.gradleProperty("benchmarkConnections")
val benchmarkWarmup = providers.gradleProperty("benchmarkWarmup")
val benchmarkDuration = providers.gradleProperty("benchmarkDuration")
val benchmarkOrder = providers.gradleProperty("benchmarkOrder")
val benchmarkLabel = providers.gradleProperty("benchmarkLabel")

fun options(name: String): List<String> {
    val out = benchmarkOutputDir.getOrElse("build/benchmark-evidence/$name")
    val args = mutableListOf("--out", out, "--label", benchmarkLabel.getOrElse(name))
    benchmarkUrl.orNull?.let { args.addAll(listOf("--url", it)) }
    benchmarkPort.orNull?.let { args.addAll(listOf("--port", it)) }
    return args
}

val smoke = tasks.register<JavaExec>("serverBenchmarkSmoke") {
    group = "benchmark"
    description = "Short deterministic harness execution check; retains evidence-format output only."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.jsgalactic.axiom.benchmark.server.Main")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    workingDir = rootProject.projectDir
    args = options("smoke") + listOf(
        "--order", "AB",
        "--rate", benchmarkRate.getOrElse("40"),
        "--connections", benchmarkConnections.getOrElse("4"),
        "--warmup", benchmarkWarmup.getOrElse("0ms"),
        "--duration", benchmarkDuration.getOrElse("400ms"),
        "--timeout", "5s")
}

val full = tasks.register<JavaExec>("serverBenchmark") {
    group = "benchmark"
    description = "Full controlled paired workload; requires dedicated hardware for any comparison."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.jsgalactic.axiom.benchmark.server.Main")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    workingDir = rootProject.projectDir
    args = options("controlled") + listOf(
        "--order", benchmarkOrder.getOrElse("AB,BA,BA,AB"),
        "--rate", benchmarkRate.getOrElse("200"),
        "--connections", benchmarkConnections.getOrElse("16"),
        "--warmup", benchmarkWarmup.getOrElse("2s"),
        "--duration", benchmarkDuration.getOrElse("30s"),
        "--timeout", "10s")
}

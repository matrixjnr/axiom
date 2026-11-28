// Applied by the four modules with protocol parsers. Jazzer 0.30.0's JUnit integration runs on
// the project's JUnit 6.1.3 platform (verified by the regression tests and the fuzz tasks), so the
// normal test runtime does not need to be downgraded.
plugins {
    id("axiom.java-test")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
dependencies {
    // Test only: Jazzer, its API (FuzzedDataProvider) and the JUnit extension never reach a
    // published artifact or a consumer's classpath.
    "testImplementation"(libs.findLibrary("jazzer-junit").get())
}

// The same fixed inputs for every CI run: seed, at most 10,000 executions and a 60-second time
// budget (whichever ends first). Jazzer passes the remaining libFuzzer flags through JUnit
// configuration parameters; the first argument is the conventional argv[0] placeholder.
val fuzzSeed = "20261128"
val fuzzRuns = "10000"
val fuzzSeconds = "60"

tasks.register<Test>("fuzz") {
    group = "verification"
    description = "Runs this module's Jazzer fuzz target with a fixed seed and bounded executions."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    filter { includeTestsMatching("*FuzzTest") }
    environment("JAZZER_FUZZ", "1")
    systemProperty("jazzer.internal.arg.0", "fake_argv0")
    systemProperty("jazzer.internal.arg.1", "-seed=$fuzzSeed")
    systemProperty("jazzer.internal.arg.2", "-runs=$fuzzRuns")
    systemProperty("jazzer.internal.arg.3", "-max_total_time=$fuzzSeconds")
    systemProperty("jazzer.internal.arg.4", "-timeout=10")
    systemProperty("jazzer.internal.arg.5", "-max_len=8192")
}

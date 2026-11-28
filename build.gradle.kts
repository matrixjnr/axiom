plugins {
    base
    id("axiom.publication-coverage")
    id("axiom.docs-site")
    `jacoco-report-aggregation`
}

val modules = subprojects.filter { it.buildFile.isFile }
tasks.named("check") { dependsOn(modules.map { "${it.path}:check" }) }
// The convention checks themselves (publication coverage, module boundaries) have unit tests in
// build-logic; an included build's own check is not run by the root check unless wired here.
tasks.named("check") { dependsOn(gradle.includedBuild("build-logic").task(":check")) }
tasks.named("assemble") { dependsOn(modules.map { "${it.path}:assemble" }) }

for (operation in listOf("apiDump", "apiCheck", "apiUpdate", "captureApiArtifact", "apiArtifactCheck")) {
    tasks.register(operation) {
        group = "verification"
        description = "Runs $operation for every published Java module."
        dependsOn(provider {
            subprojects.filter { it.pluginManager.hasPlugin("axiom.api-signatures") }
                .map { "${it.path}:$operation" }
        })
    }
}

val artifactInventory = tasks.register<WriteApiArtifactInventory>("writeApiArtifactInventory") {
    destination.set(layout.buildDirectory.file("api-artifacts/inventory.properties"))
}
subprojects {
    val module = this
    pluginManager.withPlugin("axiom.api-signatures") {
        artifactInventory.configure {
            manifests.from(module.tasks.named<CaptureApiArtifact>("captureApiArtifact")
                .flatMap { it.destination.file("manifest.properties") })
        }
    }
}
tasks.named("captureApiArtifact") { dependsOn(artifactInventory) }
val retainedArtifactRoot = providers.gradleProperty("apiBaselineDir")
val artifactRootDirectory = layout.projectDirectory
// Validate before any task (including clean) can remove a retained baseline.
if (retainedArtifactRoot.isPresent) {
    val retainedPath = artifactRootDirectory.dir(retainedArtifactRoot.get()).asFile.canonicalFile.toPath()
    gradle.projectsEvaluated {
        allprojects.forEach { module ->
            val generatedPath = module.layout.buildDirectory.get().asFile.canonicalFile.toPath()
            require(!retainedPath.startsWith(generatedPath) && !generatedPath.startsWith(retainedPath)) {
                "Retained API baseline must be outside every project's build directory: $retainedPath"
            }
        }
    }
}
val artifactInventoryCheck = tasks.register<CheckApiArtifactInventory>("checkApiArtifactInventory") {
    baseline.set(retainedArtifactRoot.map { artifactRootDirectory.dir(it) })
    baselineVersion.set(providers.gradleProperty("apiBaselineVersion"))
    currentModules.set(provider { subprojects.filter { it.pluginManager.hasPlugin("axiom.api-signatures") }.map { it.name }.sorted() })
}
tasks.named("apiArtifactCheck") { dependsOn(artifactInventoryCheck, artifactInventory) }
if (retainedArtifactRoot.isPresent) tasks.named("check") { dependsOn(artifactInventoryCheck, artifactInventory) }

// README examples: a code block marked `<!-- snippet: path -->` must equal the compiled source it
// quotes (see docs/build.md), so the examples cannot go stale silently.
val checkReadmeSnippets = tasks.register<CheckReadmeSnippets>("checkReadmeSnippets") {
    group = "verification"
    description = "Fails when a README code block differs from the compiled example source it quotes."
    readme = layout.projectDirectory.file("README.md")
    root = layout.projectDirectory
    sources.from(fileTree("examples/readme/src") { include("**/*.java") })
    sources.from(fileTree("examples/openapi/src") { include("**/*.java") })
}
tasks.named("check") { dependsOn(checkReadmeSnippets) }

// The same guarantee for the OpenAPI guide, whose examples are compiled and tested in examples/openapi.
val checkOpenApiGuideSnippets = tasks.register<CheckReadmeSnippets>("checkOpenApiGuideSnippets") {
    group = "verification"
    description = "Fails when a code block of docs/openapi.md differs from the compiled example source it quotes."
    readme = layout.projectDirectory.file("docs/openapi.md")
    root = layout.projectDirectory
    sources.from(fileTree("examples/openapi/src") { include("**/*.java") })
}
tasks.named("check") { dependsOn(checkOpenApiGuideSnippets) }

// Test split (see docs/build.md): `unitTest` runs every module's `test` (no real sockets),
// `integrationTest` every module's `integrationTest` (tests tagged integration, plus the whole
// integration-tests module). Both are part of each module's check.
fun testTasks(name: String) = provider {
    subprojects.filter { name in it.tasks.names }.map { "${it.path}:$name" }
}
tasks.register("unitTest") {
    group = "verification"
    description = "Runs the unit tests (each module's test task) of all modules."
    dependsOn(testTasks("test"))
}
tasks.register("integrationTest") {
    group = "verification"
    description = "Runs the integration tests (each module's integrationTest task) of all modules."
    dependsOn(testTasks("integrationTest"))
}

// Fuzzing is deliberately not part of `check`: `test` runs each target in fast, deterministic
// regression mode against the committed seed corpus, while `fuzz` runs the four targets with the
// fixed seed recorded in axiom.fuzz. See docs/build.md#fuzzing.
tasks.register("fuzz") {
    group = "verification"
    description = "Runs every module's Jazzer fuzz target with a fixed seed and a bounded budget."
    dependsOn(provider {
        subprojects.filter { "fuzz" in it.tasks.names }.map { "${it.path}:fuzz" }
    })
}

// The CI unit-test matrix is generated from this task, so a module with unit tests cannot be left
// out of CI: `./gradlew -q unitTestMatrix` prints {"include":[{"module":..,"path":..},..]} for every
// module whose `test` task is enabled and has at least one test class not tagged integration.
tasks.register("unitTestMatrix") {
    group = "verification"
    description = "Prints the GitHub Actions matrix of modules that have unit tests, as JSON."
    val matrix = objects.property<String>()
    // Evaluated after the modules are configured; the task output is only the printed JSON.
    matrix.set(provider {
        subprojects
            .filter { "test" in it.tasks.names && it.tasks.named("test").get().enabled }
            .filter { module ->
                module.fileTree("src/test/java") { include("**/*.java") }.files.map { it.readText() }
                    .any { it.contains("@Test") && !it.contains("Tag(\"integration\")") }
            }
            .joinToString(",", prefix = "{\"include\":[", postfix = "]}") { module ->
                val path = module.path.removePrefix(":")
                "{\"module\":\"${path.replace(':', '-')}\",\"path\":\":$path\",\"dir\":\"${path.replace(':', '/')}\"}"
            }
    })
    doLast { println(matrix.get()) }
}

// Coverage (see docs/build.md). The aggregated report covers the library modules and the
// integration-tests module, from the execution data of both test tasks. The BOM has no code;
// examples and benchmarks are not library code. No class is excluded.
jacoco { toolVersion = libs.versions.jacoco.get() }
val coverageModules = listOf("axiom-core", "axiom-server", "axiom-http", "axiom-json", "axiom-test",
    "axiom-starter", "axiom-validation", "axiom-validation-jakarta", "axiom-security", "axiom-security-jwt",
    "axiom-metrics", "axiom-metrics-micrometer", "axiom-otel", "axiom-openapi", "axiom-openapi-ui",
    "axiom-grpc", "axiom-graphql", "axiom-jdbc", "axiom-jta", "axiom-jpa", "integration-tests")
dependencies { coverageModules.forEach { jacocoAggregation(project(":$it")) } }
reporting {
    reports {
        register<JacocoCoverageReport>("testCodeCoverageReport") { testSuiteName = "test" }
        register<JacocoCoverageReport>("integrationTestCodeCoverageReport") { testSuiteName = "integrationTest" }
    }
}
val unitCoverage = tasks.named<JacocoReport>("testCodeCoverageReport")
val integrationCoverage = tasks.named<JacocoReport>("integrationTestCodeCoverageReport")
tasks.register<JacocoReport>("coverageReport") {
    group = "verification"
    description = "Runs the tests and writes the per-module and the aggregated JaCoCo reports " +
        "(build/reports/jacoco/coverageReport)."
    executionData.from(unitCoverage.map { it.executionData }, integrationCoverage.map { it.executionData })
    classDirectories.from(unitCoverage.map { it.classDirectories })
    sourceDirectories.from(unitCoverage.map { it.sourceDirectories })
    reports {
        xml.required = true
        html.required = true
    }
    dependsOn(coverageModules.filter { it != "integration-tests" }.map { ":$it:jacocoTestReport" })
}

// CI collects build/jacoco/test.exec and build/jacoco/integrationTest.exec in its test jobs and
// downloads them into the workspace. This task writes the combined report from those files into
// build/reports/jacoco/aggregateCoverage; it has no test dependencies, so nothing runs twice.
tasks.register<JacocoReport>("aggregateCoverage") {
    group = "verification"
    description = "Writes the combined JaCoCo report from supplied execution data without running tests."
    executionData.setFrom(fileTree(rootDir) { include("*/build/jacoco/*.exec") })
    classDirectories.setFrom(files(coverageModules.map { file("$it/build/classes/java/main") }))
    sourceDirectories.setFrom(files(coverageModules.map { file("$it/src/main/java") }))
    reports {
        xml.required = true
        html.required = true
    }
}

// Consumer compatibility: publish every module into build/compat-repo and build small
// Gradle (Kotlin and Groovy DSL) and Maven projects against it. Slow, so not part of check.
val compatRepo = layout.buildDirectory.dir("compat-repo")
val cleanCompatRepo = tasks.register<Delete>("cleanCompatRepo") { delete(compatRepo) }
subprojects {
    tasks.withType<PublishToMavenRepository>().configureEach { mustRunAfter(cleanCompatRepo) }
}
val publishCompatRepo = tasks.register("publishCompatRepo") {
    group = "verification"
    description = "Publishes all modules to build/compat-repo."
    dependsOn(cleanCompatRepo)
    dependsOn(provider {
        subprojects.filter { it.pluginManager.hasPlugin("maven-publish") }
            .map { "${it.path}:publishAllPublicationsToCompatRepository" }
    })
}

// Release staging: a signed Maven layout that the Release workflow bundles for the Central Portal.
// It is never part of check and requires real POM metadata and a signing key (see the publish plugin).
val releaseRepo = layout.buildDirectory.dir("release-repository")
val cleanReleaseRepo = tasks.register<Delete>("cleanReleaseRepo") { delete(releaseRepo) }
tasks.withType<PublishToMavenRepository>().configureEach { mustRunAfter(cleanReleaseRepo) }
tasks.register("publishReleaseRepository") {
    group = "publishing"
    description = "Publishes signed release artifacts to build/release-repository."
    dependsOn(cleanReleaseRepo)
    dependsOn(provider {
        subprojects.filter { it.pluginManager.hasPlugin("maven-publish") }
            .map { "${it.path}:publishAllPublicationsToReleaseRepository" }
    })
}
val compatVersion = project.version.toString()
val windowsHost = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
val gradleLauncher = file(if (windowsHost) "gradlew.bat" else "gradlew").absolutePath
val mavenLauncher = if (windowsHost) "mvn.cmd" else "mvn"
val compatGradle = listOf("gradle-kotlin", "gradle-groovy").map { consumer ->
    tasks.register<Exec>("compatibility-$consumer") {
        group = "verification"
        description = "Builds and runs the $consumer consumer against locally published artifacts."
        dependsOn(publishCompatRepo)
        workingDir = file("compatibility/$consumer")
        commandLine(gradleLauncher, "--console=plain", "--no-daemon",
            "-PaxiomRepo=${compatRepo.get().asFile.toURI()}", "-PaxiomVersion=$compatVersion", "compatibilityCheck")
    }
}
val mavenAvailable = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, mavenLauncher).canExecute() }
val compatMaven = tasks.register<Exec>("compatibility-maven") {
    group = "verification"
    description = "Builds and runs the Maven consumer against locally published artifacts (needs mvn on PATH)."
    dependsOn(publishCompatRepo)
    enabled = mavenAvailable // skipped, with a SKIPPED status, where mvn is not installed
    workingDir = file("compatibility/maven")
    // --strict-checksums fails on a mismatch with the checksums the repositories publish; Maven has
    // no committed verification metadata, so this is the weaker equivalent (see docs/build.md).
    commandLine(mavenLauncher, "--batch-mode", "--no-transfer-progress", "--strict-checksums",
        "-Daxiom.repo=${compatRepo.get().asFile.toURI()}", "-Daxiom.version=$compatVersion",
        "-Dmaven.repo.local=${layout.buildDirectory.dir("compat-m2").get().asFile}", "verify")
}
tasks.register("compatibilityTest") {
    group = "verification"
    description = "Runs the Gradle (Kotlin, Groovy) and Maven consumer compatibility builds."
    dependsOn(compatGradle, compatMaven)
}

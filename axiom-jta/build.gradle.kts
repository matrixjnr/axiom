plugins {
    id("axiom.java-library")
    id("axiom.integration-test")
}

dependencies {
    api(project(":axiom-core"))
    // Only the JTA API is pinned here. A transaction manager (Narayana, Atomikos, ...) is owned
    // by the application and is never a dependency of this module or of core.
    implementation(libs.jakarta.transaction.api)
    // Tests drive the middleware through the in-memory client and a live listener with a real
    // coordinator. Narayana is test-only; the adapter still bundles no transaction manager.
    testImplementation(project(":axiom-test"))
    testImplementation(libs.narayana.jta)
    testRuntimeOnly(libs.jboss.transaction.spi)
    testRuntimeOnly(project(":axiom-http"))
}

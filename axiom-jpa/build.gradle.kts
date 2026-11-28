plugins {
    id("axiom.java-library")
    id("axiom.integration-test")
}

dependencies {
    api(project(":axiom-core"))
    // The Jakarta Persistence API stays inside this adapter: Object and generics at the API boundary.
    implementation(libs.jakarta.persistence.api)
    // Real provider and database for tests only; the adapter publishes neither.
    testImplementation(libs.hibernate.core)
    testImplementation(libs.h2)
    // Axiom.create() discovers the runtime provider on the test classpath; the live listener
    // integration test needs the HTTP transport at test runtime only.
    testRuntimeOnly(project(":axiom-server"))
    testRuntimeOnly(project(":axiom-http"))
}

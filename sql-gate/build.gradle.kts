// Issue #1's build gate: refuses SQL built from runtime values. `./gradlew sqlInjectionGate` runs it over every
// module's sources; this module's own tests pin the rules (both quoting styles, templates, concatenation, appends).
plugins {
    kotlin("jvm")
    application
}
repositories { mavenCentral() }
kotlin { jvmToolchain(25) }
application { mainClass.set("critterstack.sqlgate.SqlInjectionGateKt") }
dependencies {
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

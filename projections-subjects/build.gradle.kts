// Spike 3: Kotlin and Java aggregates/projections compiled through the KSP processor, their runtime tests, and the
// dispatch benchmark (generated `when` vs a hand-written `when` vs runtime discovery).
plugins {
    kotlin("jvm")
    id("com.google.devtools.ksp")
    id("me.champeau.jmh")
}
repositories { mavenCentral() }
kotlin { jvmToolchain(25) }
dependencies {
    implementation(project(":projections"))
    ksp(project(":projections-ksp"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    workingDir = rootProject.projectDir
}
jmh {
    profilers.set(listOf("gc"))
    (project.findProperty("jmh.includes") as String?)?.let { includes.set(listOf(it)) }
}

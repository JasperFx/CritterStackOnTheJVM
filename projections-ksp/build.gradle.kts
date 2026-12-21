// Spike 3: the KSP processor that turns conventional methods (create / apply / shouldDelete) into an evolver.
plugins { kotlin("jvm") }
repositories { mavenCentral() }
kotlin { jvmToolchain(25) }
dependencies {
    implementation(project(":projections"))
    implementation("com.google.devtools.ksp:symbol-processing-api:2.3.14")

    testImplementation(project(":projections-kotlin"))
    testImplementation("dev.zacsweers.kctfork:core:0.16.0")
    testImplementation("dev.zacsweers.kctfork:ksp:0.16.0")
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    workingDir = rootProject.projectDir
}

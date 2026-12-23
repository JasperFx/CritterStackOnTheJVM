// #35: test support for applications and for the port's own tests. Its own module, so that production jars carry no
// JUnit dependency: nothing in `marten` or `weasel` depends on it.
plugins {
    kotlin("jvm")
    `java-library`
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

dependencies {
    api(project(":marten"))

    // The application's own JUnit Jupiter is the one that runs: this module compiles against the API and does not
    // put a version of it on anyone's runtime classpath. Only MartenExtension, @MartenTest and the base contexts
    // touch JUnit; the other helpers work under any test framework.
    compileOnlyApi(platform("org.junit:junit-bom:6.0.3"))
    compileOnlyApi("org.junit.jupiter:junit-jupiter-api")

    testImplementation(testFixtures(project(":marten")))
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.junit.platform:junit-platform-testkit")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    if (project.hasProperty("skipDisruptive")) useJUnitPlatform { excludeTags("disruptive") }
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir
}

plugins {
    kotlin("jvm") version "2.5.0"
    `java-test-fixtures`
    id("me.champeau.jmh") version "0.7.4"
    id("com.google.devtools.ksp") version "2.3.14" apply false
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

dependencies {
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.slf4j:slf4j-nop:2.0.17")

    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("eu.rekawek.toxiproxy:toxiproxy-java:2.1.11")

    // Shared test infrastructure (Db, Toxi, WireCounter, Results, Fixtures, Matrix), also used by :spring.
    testFixturesApi("org.postgresql:postgresql:42.7.15")
    testFixturesApi("com.zaxxer:HikariCP:7.1.0")
    testFixturesApi("eu.rekawek.toxiproxy:toxiproxy-java:2.1.11")

    // Comparators for the retry-overhead benchmark only (never on the library's own path).
    jmh("io.github.resilience4j:resilience4j-retry:2.4.0")
    jmh("org.springframework:spring-core:7.1.1")
}

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL; showStandardStreams = false }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
}

jmh {
    // One task runs every benchmark: ./gradlew jmh  (filter with -Pjmh.includes=Builder)
    profilers.set(listOf("gc"))
    jvmArgs.set(listOf("-Xms2g", "-Xmx2g"))
    resultFormat.set("JSON")
    (project.findProperty("jmh.includes") as String?)?.let { includes.set(listOf(it)) }
    (project.findProperty("jmh.fork") as String?)?.let { fork.set(it.toInt()) }
    (project.findProperty("jmh.wi") as String?)?.let { warmupIterations.set(it.toInt()) }
    (project.findProperty("jmh.i") as String?)?.let { iterations.set(it.toInt()) }
    (project.findProperty("jmh.profilers") as String?)?.let { profilers.set(it.split("|")) }
    (project.findProperty("jmh.jvmArgsAppend") as String?)?.let { jvmArgsAppend.set(it.split(" ")) }
    (project.findProperty("jmh.resultsFile") as String?)?.let { resultsFile.set(project.file(it)) }
}

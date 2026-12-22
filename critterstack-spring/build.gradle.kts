// Spike 2: the Spring integration, kept out of marten so marten has no Spring dependency
// (the eventual -spring / -spring-modulith split).
plugins {
    kotlin("jvm")
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

// The core uses slf4j-nop; Spring Boot brings Logback.
configurations.all { exclude(group = "org.slf4j", module = "slf4j-nop") }

dependencies {
    implementation(project(":marten"))
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.1"))
    implementation(platform("org.springframework.modulith:spring-modulith-bom:2.2.0"))
    implementation("org.springframework:spring-jdbc")
    implementation("org.springframework:spring-tx")
    implementation("org.springframework.modulith:spring-modulith-events-api")
    implementation("org.springframework.modulith:spring-modulith-events-core")

    testImplementation(testFixtures(project(":marten")))
    testImplementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.1"))
    testImplementation(platform("org.springframework.modulith:spring-modulith-bom:2.2.0"))
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.modulith:spring-modulith-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("tools.jackson.core:jackson-databind") // to define a JsonMapper bean (Q5)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // -PskipDisruptive leaves out the tests that inject Toxiproxy toxics or restart or disconnect the spike containers
    if (project.hasProperty("skipDisruptive")) useJUnitPlatform { excludeTags("disruptive") }
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir // build/spike-results lands next to spike 1's
    // Allocation attribution: ./gradlew :critterstack-spring:test --tests '*ModulithAllocationProfile*' -Pasprof=/path/libasyncProfiler.dylib
    (project.findProperty("asprof") as String?)?.let {
        jvmArgs("-agentpath:$it=start,event=alloc,collapsed,file=${rootProject.projectDir}/profiles/spring-alloc.collapsed")
        systemProperty("spike.profile", "true")
    }
}

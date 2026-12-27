// critterstack-spring-modulith (net.jasperfx.critterstack.spring.modulith): Spring Modulith (spike 2 Q4, #11, #13):
// PublishIncomingEventsBeforeCommit, a session listener, publishes appended events inside the Spring transaction of
// modes B and C, and PublicationFoldIn folds Modulith's publication insert into the store's own composite. Depends on
// critterstack-spring (the transaction modes) and Spring Modulith; its tests run on Spring Boot with Modulith's JDBC
// event publication registry.
plugins {
    kotlin("jvm")
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

// The core uses slf4j-nop; Spring Boot brings Logback.
configurations.all { exclude(group = "org.slf4j", module = "slf4j-nop") }

@Suppress("UNCHECKED_CAST")
val modulith = "org.springframework.modulith:spring-modulith-bom:${(rootProject.extra["modulithVersions"] as List<String>).first()}"

dependencies {
    api(project(":critterstack-spring"))
    implementation(project(":marten"))
    implementation(platform(modulith))
    implementation("org.springframework.modulith:spring-modulith-events-api")
    implementation("org.springframework.modulith:spring-modulith-events-core")

    testImplementation(testFixtures(project(":critterstack-spring")))
    testImplementation(testFixtures(project(":marten")))
    testImplementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.1"))
    testImplementation(platform(modulith))
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.modulith:spring-modulith-starter-jdbc")
    testImplementation("org.springframework.modulith:spring-modulith-events-jdbc") // JdbcRepositorySettings; the starter has it at runtime only
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("tools.jackson.core:jackson-databind") // the serializer against Modulith's default one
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
    // Allocation attribution: ./gradlew :critterstack-spring-modulith:test --tests '*ModulithAllocationProfile*' -Pasprof=/path/libasyncProfiler.dylib
    (project.findProperty("asprof") as String?)?.let {
        jvmArgs("-agentpath:$it=start,event=alloc,collapsed,file=${rootProject.projectDir}/profiles/spring-alloc.collapsed")
        systemProperty("spike.profile", "true")
    }
}

// modulithCompatibilityTest: these tests on every supported Modulith
apply(from = rootProject.file("gradle/modulith-compatibility.gradle.kts"))

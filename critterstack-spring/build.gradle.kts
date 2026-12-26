// critterstack-spring (net.jasperfx.critterstack.spring): the Spring Framework integration, kept out of marten so marten
// has no Spring dependency. Spring Framework only, no Spring Boot (the starter is #12) and no Spring Modulith (that is
// critterstack-spring-modulith, #11): transaction modes B (SpringStartedTransactions) and C (JoinedTransactions) on
// #10's TransactionStrategy. Its tests run on a plain Spring Framework context, so Boot never reaches its classpath.
plugins {
    kotlin("jvm")
    `java-test-fixtures`
}

repositories { mavenCentral() }

kotlin { jvmToolchain(25) }

dependencies {
    implementation(project(":marten"))
    // Spring Framework 7.1.1, the version Spring Boot 4.2.1 manages (critterstack-spring-modulith's tests run on Boot).
    implementation(platform("org.springframework:spring-framework-bom:7.1.1"))
    implementation("org.springframework:spring-jdbc")
    implementation("org.springframework:spring-tx")

    // Spike 2's shared test harness (net.jasperfx.critterstack.spring.testing): the fault matrix and the mode-C
    // service, also used by critterstack-spring-modulith's tests.
    testFixturesApi(project(":marten"))
    testFixturesApi(testFixtures(project(":marten")))
    testFixturesApi(platform("org.springframework:spring-framework-bom:7.1.1"))
    testFixturesApi("org.springframework:spring-context")
    testFixturesApi("org.springframework:spring-jdbc")
    testFixturesApi("org.springframework:spring-tx")

    testImplementation(testFixtures(project(":marten")))
    // Mode B under JpaTransactionManager (#14): JPA on the TEST classpath only, never in main or in the fixtures.
    // Hibernate at the version Spring Boot 4.2.1 manages.
    testImplementation("org.springframework:spring-orm")
    testImplementation("org.hibernate.orm:hibernate-core:7.4.18.Final")
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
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
}

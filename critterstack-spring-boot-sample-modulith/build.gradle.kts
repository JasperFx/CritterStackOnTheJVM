// critterstack-spring-boot-sample-modulith (sample): #13's sample application, plain Java on the Modulith starter alone: one
// module appends events, another listens. Never published. Its tests run it in the transaction modes spring-started and
// joined, each on a PostgreSQL container of its own that Testcontainers starts, so they need no Compose database, only Docker.
plugins { java }

repositories { mavenCentral() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }

configurations.all { exclude(group = "org.slf4j", module = "slf4j-nop") }

val boot = "org.springframework.boot:spring-boot-dependencies:4.2.1"

dependencies {
    implementation(platform(boot))
    implementation(project(":critterstack-spring-boot-starter-modulith"))

    testImplementation(platform(boot))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
}

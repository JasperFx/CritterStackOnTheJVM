// critterstack-spring-boot-sample (sample): #12's sample application, plain Java on the starter alone, as an
// application would use it. Never published. Its tests run it in the transaction modes owned, spring-started and
// joined, each on a PostgreSQL container of its own that Testcontainers starts and @ServiceConnection connects, so
// they need no Compose database, only Docker.
plugins { java }

repositories { mavenCentral() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }

configurations.all { exclude(group = "org.slf4j", module = "slf4j-nop") }

val boot = "org.springframework.boot:spring-boot-dependencies:4.2.1"

dependencies {
    implementation(platform(boot))
    implementation(project(":critterstack-spring-boot-starter"))
    implementation("org.springframework.boot:spring-boot-starter-actuator")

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

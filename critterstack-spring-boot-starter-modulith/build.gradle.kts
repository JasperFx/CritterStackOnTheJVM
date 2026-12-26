// critterstack-spring-boot-starter-modulith (#13): what an application with Spring Modulith puts on its classpath, in place
// of critterstack-spring-boot-starter. An empty jar: that starter, the store's Modulith integration, and Modulith with its
// JDBC event publication registry. The auto-configuration is in critterstack-spring-boot-autoconfigure; its Modulith part
// is tested here, because here is the classpath it is for.
plugins { `java-library` }

repositories { mavenCentral() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }

configurations.all { exclude(group = "org.slf4j", module = "slf4j-nop") }

val boot = "org.springframework.boot:spring-boot-dependencies:4.2.1"
@Suppress("UNCHECKED_CAST")
val modulithVersion = (rootProject.extra["modulithVersions"] as List<String>).first()
val modulith = "org.springframework.modulith:spring-modulith-bom:$modulithVersion"

dependencies {
    api(project(":critterstack-spring-boot-starter"))
    api(project(":critterstack-spring-modulith"))
    api(platform(modulith))
    api("org.springframework.modulith:spring-modulith-starter-jdbc")

    testImplementation(platform(boot))
    testImplementation(testFixtures(project(":marten")))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testImplementation("org.springframework.modulith:spring-modulith-events-core")
    testImplementation("org.springframework.modulith:spring-modulith-events-jdbc")
    // the other registries: no test starts a MongoDB or a Neo4j, and their clients connect at the first use
    testImplementation("org.springframework.modulith:spring-modulith-events-jpa")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa")
    testImplementation("org.springframework.modulith:spring-modulith-events-mongodb")
    testImplementation("org.springframework.boot:spring-boot-starter-data-mongodb")
    testImplementation("org.springframework.modulith:spring-modulith-events-neo4j:$modulithVersion") // not in Modulith's BOM
    testImplementation("org.springframework.boot:spring-boot-starter-data-neo4j")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir
}

// modulithCompatibilityTest: these tests on every supported Modulith
apply(from = rootProject.file("gradle/modulith-compatibility.gradle.kts"))

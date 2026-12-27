// critterstack-spring-boot-autoconfigure (net.jasperfx.critterstack.spring.boot): the Spring Boot 4 auto-configuration
// (#12). Boot 4 only. Plain Java on purpose: Boot's two annotation processors, which write the metadata of the
// `critterstack.*` properties and of the auto-configuration's conditions, run on javac only.
plugins { `java-library` }

repositories { mavenCentral() }

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }

// The core uses slf4j-nop; Spring Boot brings Logback.
configurations.all { exclude(group = "org.slf4j", module = "slf4j-nop") }

val boot = "org.springframework.boot:spring-boot-dependencies:4.2.1"
@Suppress("UNCHECKED_CAST")
val modulith = "org.springframework.modulith:spring-modulith-bom:${(rootProject.extra["modulithVersions"] as List<String>).first()}"

dependencies {
    api(project(":marten"))
    api(project(":critterstack-spring"))
    implementation(platform(boot))
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    implementation("org.springframework.boot:spring-boot-jdbc")
    implementation("org.springframework.boot:spring-boot-sql")
    implementation("org.springframework.boot:spring-boot-transaction")

    // Optional: each is asked for with a class condition, and none reaches an application that does not have it.
    compileOnly(platform(boot))
    compileOnly("com.zaxxer:HikariCP")
    compileOnly("org.springframework:spring-orm")
    compileOnly("org.springframework.boot:spring-boot-health")
    compileOnly("org.springframework.boot:spring-boot-actuator-autoconfigure")
    compileOnly(project(":critterstack-spring-modulith"))
    compileOnly(platform(modulith))
    compileOnly("org.springframework.modulith:spring-modulith-events-core")
    compileOnly("org.springframework.modulith:spring-modulith-events-jdbc")

    annotationProcessor(platform(boot))
    annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")
    annotationProcessor("org.springframework.boot:spring-boot-autoconfigure-processor")

    testImplementation(platform(boot))
    testImplementation(testFixtures(project(":marten")))
    testImplementation(project(":critterstack-spring-modulith"))
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa")
    // open-in-view, which Boot has in a servlet application only. Not Boot's web starter, which would make the tests' other applications web ones.
    testImplementation("org.springframework:spring-webmvc")
    testImplementation("jakarta.servlet:jakarta.servlet-api")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The configuration processor reads the module's hand-written additions to the metadata.
tasks.compileJava { inputs.files(tasks.processResources) }

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
    workingDir = rootProject.projectDir
}

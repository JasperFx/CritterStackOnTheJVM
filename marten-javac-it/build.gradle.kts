// #10: a Java user of the pipeline, javac only (no Kotlin plugin, no KSP), with NO HikariCP: configures the command
// pipeline through the builders and a TransactionStrategy written in Java, against PostgreSQL. The Kotlin stdlib is
// on the runtime classpath (weasel and marten are Kotlin), but nothing here is compiled by Kotlin.
plugins { java }
repositories { mavenCentral() }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
dependencies {
    implementation(project(":marten"))
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
// The spike schema, read straight from weasel's test fixtures: depending on the fixtures would bring HikariCP.
sourceSets["test"].resources.srcDir(rootProject.file("weasel/src/testFixtures/resources"))
tasks.test {
    useJUnitPlatform()
    maxParallelForks = 1
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
}
// Prove it: HikariCP is optional in weasel (#10), so it must not reach a consumer's classpath.
tasks.register("assertNoHikari") {
    val cp = configurations.named("testRuntimeClasspath")
    doLast {
        val hikari = cp.get().files.filter { it.name.startsWith("HikariCP") }
        check(hikari.isEmpty()) { "HikariCP reached a plain consumer's classpath: $hikari" }
        println("marten-javac-it runtime classpath has no HikariCP: ${cp.get().files.map { it.name }}")
    }
}
tasks.test { dependsOn("assertNoHikari") }

// The comparison with each supported Spring Modulith (#13). Applied by the modules that write or read what is Modulith's:
// its publication row, its repository's methods, its settings.
//
// The module's `test` runs on the first of `modulithVersions` (the root build.gradle.kts), which the module is compiled
// with. This adds one Test task per further version, the same tests on that version's jars, and
// `modulithCompatibilityTest`, which runs them all. `modulesTest`, and so `localGate`, includes it.
//
// `-PmodulithVersion=2.3.0` adds a version for one run, to try it before it is supported.
@Suppress("UNCHECKED_CAST")
val versions = rootProject.extra["modulithVersions"] as List<String>
val test = tasks.named<Test>("test")

val others = versions.drop(1).map { version ->
    val classpath = configurations.create("modulith${version}RuntimeClasspath") {
        isCanBeConsumed = false
        extendsFrom(configurations.getByName("testRuntimeClasspath"))
        val source = configurations.getByName("testRuntimeClasspath").attributes
        for (key in source.keySet()) @Suppress("UNCHECKED_CAST") attributes.attribute(key as Attribute<Any>, source.getAttribute(key)!!)
        resolutionStrategy.eachDependency { if (requested.group == "org.springframework.modulith") useVersion(version) }
    }
    val main = extensions.getByType<SourceSetContainer>()
    tasks.register<Test>("modulith${version}Test") {
        group = "verification"
        description = "The tests of `test` on Spring Modulith $version."
        testClassesDirs = main.getByName("test").output.classesDirs
        this.classpath = main.getByName("test").output + main.getByName("main").output + classpath
        useJUnitPlatform { if (project.hasProperty("skipDisruptive")) excludeTags("disruptive") }
        maxParallelForks = 1
        testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
        systemProperty("spike.pg", System.getProperty("spike.pg") ?: "")
        workingDir = rootProject.projectDir
        mustRunAfter(test) // one database
    }
}

tasks.register("modulithCompatibilityTest") {
    group = "verification"
    description = "This module's tests on every supported Spring Modulith: ${versions.joinToString(", ")}."
    dependsOn(test, others)
}

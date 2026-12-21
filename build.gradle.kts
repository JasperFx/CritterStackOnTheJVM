// The root project has no sources: every package is a module (see settings.gradle.kts).
plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("me.champeau.jmh") version "0.7.4" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
}

// CI's two test runs (issue #3), and their stable local entry points. Owner direction: the low-level database code
// keeps a test run of its own, whatever its module ends up being called or wherever its code moves. Today that code is
// the `weasel` module; when it moves, change the list here and nothing else.
val databaseLayerProjects = listOf(":weasel")

tasks.register("databaseLayerTest") {
    group = "verification"
    description = "Tests of the low-level database code: command building, batched execution, retries, migrations."
    dependsOn(databaseLayerProjects.map { "$it:test" })
}

tasks.register("modulesTest") {
    group = "verification"
    description = "Every other module's tests (everything but databaseLayerTest's)."
    dependsOn(subprojects.map { it.path }.filter { it !in databaseLayerProjects }.map { "$it:test" })
}

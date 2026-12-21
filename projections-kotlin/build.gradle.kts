// Spike 3: Kotlin-only runtime pieces (suspend evolvers). The Java API module stays free of Kotlin.
plugins { kotlin("jvm") }
repositories { mavenCentral() }
kotlin { jvmToolchain(25) }
dependencies {
    api(project(":projections"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}

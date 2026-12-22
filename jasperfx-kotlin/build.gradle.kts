// Spike 3: Kotlin-only runtime pieces (suspend evolvers). The Java API module stays free of Kotlin.
plugins { kotlin("jvm") }
repositories { mavenCentral() }
kotlin { jvmToolchain(25) }
dependencies {
    api(project(":jasperfx"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
dependencies {
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test { useJUnitPlatform() }

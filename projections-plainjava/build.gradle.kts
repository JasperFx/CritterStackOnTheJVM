// Spike 3, Q2: a Java user with NO Kotlin plugin, NO KSP and NO Kotlin stdlib: javac only.
plugins { java }
repositories { mavenCentral() }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
dependencies {
    implementation(project(":projections"))
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test { useJUnitPlatform() }
// Prove it: fail the build if anything Kotlin reaches this module's classpath.
tasks.register("assertNoKotlin") {
    val cp = configurations.named("testRuntimeClasspath")
    doLast {
        val kotlin = cp.get().files.filter { it.name.startsWith("kotlin") }
        check(kotlin.isEmpty()) { "Kotlin on a plain-javac module's classpath: $kotlin" }
        println("projections-plainjava runtime classpath: ${cp.get().files.map { it.name }}")
    }
}
tasks.test { dependsOn("assertNoKotlin") }

// jasperfx (net.jasperfx.events, net.jasperfx.projections): the JasperFx / JasperFx.Events role. Spike 3: the projection runtime API, in plain Java, so a javac-only user needs no Kotlin at all.
plugins { `java-library` }
repositories { mavenCentral() }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
dependencies {
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

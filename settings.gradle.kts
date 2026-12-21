plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "critterstack-jvm"

// The first three packages (issue #2), with the provisional CritterStack.* naming:
include("core")          // CritterStack.Core: the JasperFx / JasperFx.Events role. Pure Java, no dependencies.
include("migrations")    // CritterStack.Migrations: the Weasel role, database migrations only. A skeleton for now.
include("storage")       // CritterStack.Storage: the Marten role. Batching, execution, retry (spike 1).

// Beside them:
include("core-kotlin")   // Kotlin-only additions to core (suspend evolvers)
include("core-ksp")      // the KSP processor for conventional projections (spike 3)
include("spring")        // the Spring / Spring Modulith integration (spike 2)

// Tests that need their own build shape, and spike-only code:
include("core-ksp-it")   // aggregates compiled through the KSP processor in a real Gradle build
include("core-javac-it") // the javac-only Java path: no Kotlin, no KSP
include("spikes")        // experiments, benchmarks and the disruptive error matrix, kept out of the packages

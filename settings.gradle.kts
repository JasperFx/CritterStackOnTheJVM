plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "critterstack-jvm"

// The first three packages (issue #2), with the provisional CritterStack.* naming:
include("core")          // CritterStack.Core: the JasperFx / JasperFx.Events role. Pure Java, no dependencies.
include("weasel")        // CritterStack.Weasel: low-level JDBC (command building, batched execution, retries) and migrations.
include("storage")       // CritterStack.Storage: the Marten role, built on weasel.

// Beside them:
include("core-kotlin")   // Kotlin-only additions to core (suspend evolvers)
include("core-ksp")      // the KSP processor for conventional projections (spike 3)
include("spring")        // the Spring / Spring Modulith integration (spike 2)

// Tests that need their own build shape, and spike-only code:
include("core-ksp-it")   // aggregates compiled through the KSP processor in a real Gradle build
include("core-javac-it") // the javac-only Java path: no Kotlin, no KSP
include("spikes")        // experiments, benchmarks and the disruptive error matrix, kept out of the packages
include("sql-gate")      // issue #1's build gate: no runtime value reaches SQL except as a parameter or an Identifier

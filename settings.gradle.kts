plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "jasperfx-jvm"

// Module and package names decided in issue #17: Maven group `net.jasperfx`, packages under `net.jasperfx.*`.
// The first three packages (issue #2):
include("jasperfx")      // the JasperFx / JasperFx.Events role (net.jasperfx.events, net.jasperfx.projections). Pure Java, no dependencies.
include("weasel")        // Weasel (net.jasperfx.weasel): low-level JDBC (command building, batched execution, retries) and migrations.
include("marten")        // Marten (net.jasperfx.marten): the event store and document database, built on weasel.
include("marten-test")   // #35: test support (net.jasperfx.marten.test): the JUnit Jupiter extension, base contexts, SQL logger, wire counter.

// Beside them:
include("jasperfx-kotlin")     // Kotlin-only additions to jasperfx (suspend evolvers)
include("jasperfx-ksp")        // the KSP processor for conventional projections (spike 3)
include("critterstack-spring")          // the Spring Framework integration: transaction modes B and C (spike 2, #11)
include("critterstack-spring-modulith") // the Spring Modulith event sink and publication fold-in (spike 2 Q4, #11)
include("critterstack-spring-boot-autoconfigure") // the Spring Boot 4 auto-configuration (#12). Plain Java.
include("critterstack-spring-boot-starter")       // the Spring Boot 4 starter: an empty jar (#12)
include("critterstack-spring-boot-starter-modulith") // the starter with Spring Modulith's JDBC registry: an empty jar, and the tests of the Modulith auto-configuration (#13)
include("critterstack-micrometer")      // the Micrometer integration: observations, meters, trace context (#15). No Spring.

// Tests that need their own build shape, and spike-only code:
include("jasperfx-ksp-it")     // aggregates compiled through the KSP processor in a real Gradle build
include("jasperfx-javac-it")   // the javac-only Java path: no Kotlin, no KSP
include("marten-javac-it")     // #10: the pipeline from plain Java: builders, a Java TransactionStrategy, no HikariCP
include("critterstack-spring-boot-sample") // #12: a Spring Boot application on the starter, run by its tests in transaction modes A, B and C
include("critterstack-spring-boot-sample-modulith") // #13: an application with module listeners on the Modulith starter alone, in modes B and C
include("spikes")              // experiments, benchmarks and the disruptive error matrix, kept out of the packages
include("interop")             // #24: the interop harness: a .NET console on released Marten 10 and the JVM checks that drive it
include("sql-gate")            // issue #1's build gate: no runtime value reaches SQL except as a parameter or an Identifier

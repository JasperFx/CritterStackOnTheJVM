// CritterStack.Migrations: the Weasel role, database migrations only (schema objects, delta detection, DDL apply).
// A skeleton: no spike has built anything here yet. Runtime batching and retry live in storage (decided on #2).
plugins { kotlin("jvm") }
repositories { mavenCentral() }
kotlin { jvmToolchain(25) }
dependencies {
    api(project(":core"))
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "marten-jvm-spikes"

include("spring")
// Spike 3: conventional projections
include("projections", "projections-kotlin", "projections-ksp", "projections-subjects", "projections-plainjava")

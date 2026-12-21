// CritterStack.Core: the JasperFx / JasperFx.Events role. Spike 3: the projection runtime API, in plain Java, so a javac-only user needs no Kotlin at all.
plugins { `java-library` }
repositories { mavenCentral() }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }

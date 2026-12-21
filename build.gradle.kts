// The root project has no sources: every package is a module (see settings.gradle.kts).
plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("me.champeau.jmh") version "0.7.4" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
}

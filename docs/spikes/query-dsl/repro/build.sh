#!/bin/bash
# The call-shape repro of the query DSL spike (#28). Throwaway: stub API, no SQL, no database.
#
# Compiles every call shape on its own (shapes/k/*.kt, shapes/j/*.java) against the stub API (api/) and the model
# classes (model/), runs the ones that compile, and prints one line per shape: its name, the expression, and what it
# built or the compiler's refusal. The kept output of the run this spike reports is call-shapes.txt.
#
#   ./build.sh > out/call-shapes.txt && diff out/call-shapes.txt call-shapes.txt
#
# (the one line that differs between two runs is j08's, which prints an object's identity hash).
#
# Tools: a JDK 25 on the PATH (java, javac), and the Kotlin 2.5.0 compiler. The compiler is taken from Gradle's module
# cache, where any build of this repository puts it (kotlin-compiler-embeddable 2.5.0 with the jars it needs to start).
# kotlin-reflect is on the COMPILER's class path only: the shapes are compiled with -no-reflect and run without it.
# With a kotlinc 2.5.0 distribution instead, replace the kotlinc function below with the distribution's kotlinc and
# STDLIB with its lib/kotlin-stdlib.jar (not run that way).
set -u
cd "$(dirname "$0")"
G="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
jar() { find "$G/$1" -name "$2" | head -1; }
STDLIB=$(jar org.jetbrains.kotlin/kotlin-stdlib/2.5.0 'kotlin-stdlib-2.5.0.jar')
if [ -z "$STDLIB" ]; then echo "kotlin-stdlib 2.5.0 is not in $G: build this repository once (./gradlew help)" >&2; exit 2; fi
KC="$(jar org.jetbrains.kotlin/kotlin-reflect/1.6.10 '*.jar'):$(jar org.jetbrains.kotlin/kotlin-compiler-embeddable/2.5.0 '*.jar'):$STDLIB:$(jar org.jetbrains.kotlin/kotlin-script-runtime/2.5.0 '*.jar'):$(jar org.jetbrains.kotlin/kotlin-daemon-embeddable/2.5.0 '*.jar'):$(jar org.jetbrains/annotations/23.0.0 '*.jar'):$(jar org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.8.0 '*.jar')"
kotlinc() { java -Xmx1g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 25 -nowarn "$@"; }

rm -rf out && mkdir -p out/base out/k out/j

# the stub API and the model classes: Kotlin first (it reads the Java sources), then javac
kotlinc -cp "$STDLIB" -d out/base api/Api.kt model/Model.kt api/Paths.java model/*.java 2> out/base.kotlinc.log || { cat out/base.kotlinc.log; exit 1; }
javac -nowarn -cp "out/base:$STDLIB" -d out/base api/Paths.java model/*.java 2> out/base.javac.log || { cat out/base.javac.log; exit 1; }

# Kotlin shapes: one compile to collect the refusals by file, a second without the refused files
kotlinc -cp "out/base:$STDLIB" -d out/k-try shapes/k/*.kt 2> out/k.errors.log
grep -o 'shapes/k/[a-z0-9_]*\.kt' out/k.errors.log | sort -u > out/k.failed
ls shapes/k/*.kt | grep -v -x -F -f out/k.failed > out/k.ok
kotlinc -cp "out/base:$STDLIB" -d out/k $(cat out/k.ok) 2> out/k.second.log || { echo "second kotlin compile failed"; cat out/k.second.log; }

# Java shapes: the same two passes
javac -Xmaxerrs 500 -cp "out/base:$STDLIB" -d out/j-try shapes/j/*.java 2> out/j.errors.log
grep -o 'shapes/j/[a-z0-9_]*\.java' out/j.errors.log | sort -u > out/j.failed
ls shapes/j/*.java | grep -v -x -F -f out/j.failed > out/j.ok
javac -nowarn -cp "out/base:$STDLIB" -d out/j $(cat out/j.ok) 2> out/j.second.log || { echo "second java compile failed"; cat out/j.second.log; }

# run every shape that compiled; no kotlin-reflect on this class path
javac -d out/run Run.java && java -cp "out/run:out/base:out/k:out/j:$STDLIB" Run

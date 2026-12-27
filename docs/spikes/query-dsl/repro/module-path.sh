#!/bin/bash
# Reading a Java method reference's member name when the library and the application are JPMS modules (#28).
#
# module-path/qlib is the "library": q.Names.memberOf(getter) reads the reference two ways, by calling the lambda's
# private writeReplace reflectively, and by writing it to an ObjectOutputStream that captures the SerializedLambda.
# module-path/app is the "application", whose package holds the class the reference names. The script runs it three
# times: on the module path with the package closed, on the module path with the package opened to the library, and
# on the class path. The kept output is module-path.txt.
#
#   ./module-path.sh > out/module-path.txt && diff out/module-path.txt module-path.txt
#
# Tools: a JDK 25 on the PATH (java, javac). No Kotlin.
set -eu
cd "$(dirname "$0")"
rm -rf out/mp && mkdir -p out/mp

run() { # $1 a folder name, $2 the application's module declaration
    local d="out/mp/$1"
    mkdir -p "$d/src/app" "$d/src/qlib"
    cp -R module-path/qlib/. "$d/src/qlib/"
    cp -R module-path/app/. "$d/src/app/"
    echo "$2" > "$d/src/app/module-info.java"
    javac -d "$d/mods" --module-source-path "$d/src" $(find "$d/src" -name '*.java')
    echo "$2  ->  $(java --module-path "$d/mods" -m app/app.Main)"
}

run closed 'module app { requires qlib; }'
run opened 'module app { requires qlib; opens app to qlib; }'

javac -d out/mp/classpath module-path/qlib/q/Names.java module-path/app/app/Main.java
echo "class path  ->  $(java -cp out/mp/classpath app.Main)"

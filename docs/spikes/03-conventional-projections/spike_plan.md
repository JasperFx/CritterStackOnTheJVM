# Spike: conventional projections (Create / Apply / ShouldDelete) on the JVM

**Status:** plan, 2026-12-21. Nothing built.
**Repo:** CritterStackOnTheJVM.

## Decision (Jeremy, 2026-12-21)

> "as long as we have *an* open path for Java users to override `Evolve` or `EvolveAsync`, then we can depend on the KSP
> conventions for Kotlin users as an alternative"

So Java users write `Evolve` / `EvolveAsync`, and that path must stay open and first-class. Kotlin users can also use
conventional methods through KSP. Runtime discovery (`LambdaMetafactory`) is **no longer required** for Java: keep Q3
only as an optional measurement. Q2 narrows to "a Java aggregate overriding `Evolve` works with no KSP and no Kotlin
tooling".

## The question

Can `CritterStack.*` support Marten's conventional projection methods (`Create`, `Apply`, `ShouldDelete`, with their async forms) instead of only `Evolve()` / `EvolveAsync()`? It must do so with no runtime code generation, minimal allocation, compile-time errors for bad signatures, and a path that works from plain Java.

The project brief currently says projections are `Evolve`-only, "depending on what the Kotlin version of source generators can actually do". This spike is what decides that.

## What the .NET side does today

- **One build-time generator.** `JasperFx.Events.SourceGenerator` (about 8,400 lines; 255 tests in `JasperFx.Events.SourceGenerator.Tests`) builds an evolver per projection or aggregate at compile time. Marten 10 removed runtime code generation, and there is **no runtime fallback**: a projection the generator can't handle is a build diagnostic (`DiagnosticDescriptors.cs:35`).
- **It needs two kinds of analysis:**
  1. **Declarations.** Find public `Apply`/`Create`/`ShouldDelete` methods on the type or its base classes, their parameter shapes (event type, `IEvent<T>`, metadata, other parameters), return types, and async forms (`AggregateAnalyzer.cs:62, 616, 922-939`).
  2. **Method bodies.** For explicit `Evolve` / `EvolveAsync` methods, it reads the body's `switch` cases and `is` checks to find which event types the projection handles (`ExtractEventTypesFromBody`, `AggregateAnalyzer.cs:690-712`).
- Its 255 tests are the specification for whatever the JVM builds. Port them with their names.

## The three mechanisms to compare

| Mechanism | Sees declarations | Sees method bodies | API stability | Works for Java callers | Notes |
|---|---|---|---|---|---|
| **KSP** (Kotlin Symbol Processing) | yes, Kotlin and Java sources | **no** | stable public API | only if the Java project also runs KSP through Gradle; plain `javac` builds would need a separate annotation processor | generates source; IDE support is normal |
| **K2 compiler plugin** | yes | yes (IR or FIR) | JetBrains: "unstable and introduces breaking changes in every release" | Kotlin sources only | the only route to reading method bodies; ties every release to Kotlin compiler internals |
| **Runtime discovery** (reflection once at startup, then `LambdaMetafactory` / `MethodHandle` dispatch) | yes | no | JDK-stable | yes, for any JVM language | not code generation, so it fits "no runtime codegen" in spirit; needs GraalVM reachability metadata; errors move from compile time to startup |

## Spike questions and pass conditions

| # | Question | Pass |
|---|---|---|
| Q1 | Can KSP generate a zero-reflection dispatcher (`when (event) { is A -> state.apply(event) ... }`) from conventional methods on a Kotlin aggregate, including base classes, `IEvent<T>`-style wrappers, metadata parameters and `suspend` forms? | The generated evolver passes a port of the generator's declaration tests (the declaration half of the 255) |
| Q2 | Does the same work for event and aggregate classes written in **Java** in a Gradle build that runs KSP, and what does a plain-`javac` (Maven) Java user get? | A Java aggregate projects correctly under KSP. The plain-`javac` answer is either runtime discovery or a sibling annotation processor, measured |
| Q3 | Is runtime discovery with `LambdaMetafactory` as fast and allocation-free per event as the generated `when` dispatcher once warm? | JMH `-prof gc`: within noise of the generated dispatcher, and 0 B/op from dispatch itself |
| Q4 | Does the body-scanning half matter on the JVM? | Either a sealed event hierarchy, an explicit `handles(...)` declaration or an annotation makes body scanning unnecessary, or a minimal K2 plugin is built and its upgrade cost across two Kotlin versions recorded |
| Q5 | Are errors as good as the .NET diagnostics? | A bad signature (wrong parameter order, unknown parameter type, a non-public method, a missing `Create` for a non-default-constructible aggregate) fails the build with a message naming the method, under KSP. Under runtime discovery it fails at store startup, never at the first event |
| Q6 | Incremental builds and IDE experience | KSP incremental processing works on a one-file change; the generated sources are visible to the IDE |

## Out of scope

Multi-stream and flat-table projections, projection side effects, the daemon, and any LINQ.

## The likely outcome, to test rather than assume

Inferred, not measured:
- **KSP for declarations** gives the Kotlin experience Marten users expect.
- **Runtime `LambdaMetafactory` discovery** is the Java path and the fallback.
- **Body scanning** is replaced by sealed hierarchies or an explicit declaration.
- A K2 compiler plugin is the last resort, because of its per-release breakage.

If that holds, the brief's "`Evolve`-only" becomes "`Evolve` plus conventional methods through KSP or runtime discovery".

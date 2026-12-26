# Spike 3 findings: conventional projections on the JVM

> **Renamed (issue #17, 2026-12-21).** Modules `core` → `jasperfx`, `core-kotlin` / `core-ksp` → `jasperfx-kotlin` / `jasperfx-ksp`, `core-ksp-it` / `core-javac-it` → `jasperfx-ksp-it` / `jasperfx-javac-it`, `storage` → `marten`, `spring` → `critterstack-spring`; packages `critterstack.*` → `net.jasperfx.*` (`critterstack.storage` → `net.jasperfx.marten`). The paths and commands below use the new names; the notes on earlier moves keep the names of their day.

> **Code moved (issues #2 and #7, 2026-12-21).** `EventEnvelope` is now `critterstack.events.EventEnvelope`, in `core`'s event model. The paths and commands below have been updated to the module layout: `projections` → `core`, `projections-kotlin` → `core-kotlin`, `projections-ksp` → `core-ksp`, `projections-subjects` → `core-ksp-it`, `projections-plainjava` → `core-javac-it`. The numbers were measured before the move.

**Date:** 2026-12-21. **Issue:** [#9](https://github.com/JasperFx/CritterStackOnTheJVM/issues/9). **Plan:**
[`spike_plan.md`](spike_plan.md). **Builds on:** spikes [1](../01-batching-and-resiliency/FINDINGS.md) and
[2](../02-transaction-ownership/FINDINGS.md).

**Stack:** JDK 25, Kotlin 2.5.0, KSP 2.3.14 (KSP2), kctfork 0.16.0 for in-process processor tests, JMH 1.37.

**Legend.** Everything is **measured** unless it is marked *(inferred)*.

## Verdict: **go**. The brief becomes "explicit `evolve` for everyone, plus conventional methods through KSP for Kotlin"

Jeremy's narrowed decision holds on every count:

- **Java, explicit evolve.** It works in a plain `javac` build with no KSP, no Kotlin plugin and no Kotlin stdlib on the
  classpath. The build asserts this.
- **Kotlin, KSP conventional methods.** `create` / `apply` / `shouldDelete`, base classes, envelope and metadata
  parameters, `suspend` forms, a session parameter and unconditional deletes all work. 96 of the .NET generator's
  declaration test cases are ported, with their names, and green (98 tests, counting two added parameter types). Errors are build errors that name the method.
- **No body scanning.** An explicit `evolve`'s event set comes from a sealed parameter type or `@Handles`. A K2
  compiler plugin is not needed.
- **Dispatch allocates nothing.** The generated evolver is 0 B/op, at 2.1 ns per event against 1.6 ns for a
  hand-written `when`.

The plan expected runtime `LambdaMetafactory` discovery to be the Java path. It is no longer needed (Jeremy's
decision), and it was measured only as an option: 2.8 ns per event and 0 B/op.

## What was built

| Module | Language | What |
|---|---|---|
| `jasperfx/` | **Java** | The runtime API: `EventEnvelope`, `SingleStreamProjection<S, ID, E>` (override `evolve` / `evolveAsync`), `Evolver`, `Evolvers` (one `Class.forName` per type, no classpath scan), `HandledEvents`, and the annotations `@Aggregate`, `@Handles`, `@DeleteOn`, `@Identity`, `@Ignore`. Pure Java, so a Java user needs no Kotlin. |
| `jasperfx-kotlin/` | Kotlin | `SuspendEvolver<S>`, the generated async contract, and its lookups. Kotlin-only by nature. |
| `jasperfx-ksp/` | Kotlin | The KSP processor: `Analysis.kt` (the declaration half of `AggregateAnalyzer`) and `Emitter.kt` (a `when` dispatcher). 111 tests through kctfork. |
| `jasperfx-ksp-it/` | Kotlin + Java | Aggregates and projections compiled by the processor in a real Gradle build, 7 runtime tests, and the JMH dispatch benchmark. |
| `jasperfx-javac-it/` | Java only | Q2's proof: hand-written `evolve` over a sealed type and over `@Handles`. 4 tests, plus a build check that no Kotlin jar is on the classpath. |

```bash
./gradlew :jasperfx-ksp:test :jasperfx-ksp-it:test :jasperfx-javac-it:test   # 122 tests, no database
./gradlew :jasperfx-ksp-it:jmh                                                         # dispatch cost
```

What the processor generates for a mutable aggregate (`subjects.Meter`) is the whole runtime cost:

```kotlin
class MeterEvolver() : net.jasperfx.projections.Evolver<subjects.Meter> {
    override fun evolve(snapshot: subjects.Meter?, id: Any?, event: EventEnvelope<*>): subjects.Meter? {
        val data = event.data()
        when (data) { is subjects.Closed -> if (snapshot != null && snapshot!!.shouldDelete(data)) return null; else -> {} }
        when (data) {
            is subjects.Deposited -> { val s = (snapshot ?: subjects.Meter()); s.apply(data); return s }
            is subjects.Noted -> { val s = (snapshot ?: subjects.Meter()); s.apply(data, event); return s }
            ...
        }
        return snapshot
    }
}
```

## Q1: KSP generates a zero-reflection dispatcher from conventional methods. **Pass**

The processor finds candidates from declarations only:

- **Projections:** a concrete subclass of `SingleStreamProjection` that does not override `evolve` / `evolveAsync`.
  Overriding either is a full opt-out, as on .NET.
- **Self-aggregating types:** a class with an identity (`id`, a `getId()`, or `@Identity`) and conventional methods,
  or one marked `@Aggregate`.
- **Covered aggregates:** an aggregate covered by a generating projection gets no evolver of its own (.NET's #2 rule).

The JVM-specific rules are:

- **Method names** are `create`, `apply` and `shouldDelete` (JVM camelCase).
- **Static methods** are companion-object functions in Kotlin, and `static` in Java.
- **Parameters** are classified as on .NET: the aggregate (either order), `EventEnvelope<T>` (the `IEvent<T>`
  wrapper), a raw `EventEnvelope<*>`, a `ProjectionSession`, and the event data.
- **Async:** a `suspend` handler, a `CompletionStage` return, or a session parameter makes the evolver a
  `SuspendEvolver`. `CancellationToken` has no counterpart, because coroutine cancellation covers it.
- **Deletes:** `shouldDelete` that returns false still falls through to create or apply (#652). `@DeleteOn`
  (unconditional) replaces .NET's constructor-body `DeleteEvent<T>()`.
- **Dispatch (#46, measured on Marten 10.7.0):** the most specific handled type wins, and a class before an
  interface, whatever the order of the declarations. Where a `create` and an `apply` take related event types, a
  self-aggregating type gives the event to the first handled type it matches, for the create and the apply alike,
  and a projection class asks the creates while there is no aggregate and the applies once there is one, as the
  .NET generator's two paths do (`docs/marten/EVENTS.md`, "Which method an event reaches").
- **Construction:** creates own the missing-snapshot case, including through a supertype or interface (on a
  self-aggregating type, unless the event has an `apply` of its own). Otherwise the
  evolver calls a no-arg constructor. That includes a Kotlin constructor whose parameters all have defaults, so
  initializers run (`required` members' role). It calls a private or protected one through a cached reflective
  constructor (`[UnsafeAccessor]`'s role).

### The ported specification

The source is `JasperFx.Events.SourceGenerator.Tests` at jasperfx `531b9d9c` (3.34.0). Its declaration-analysis files
hold 162 cases: 58 port directly, 58 port with a JVM-shaped substitute, and 46 are C#/Roslyn-only. **96 are ported,
under their original class and method names, and green** (98 tests, with two added parameter types), in
`jasperfx-ksp/src/test`:

| .NET test class | Cases | Ported | Not ported, and why |
|---|---|---|---|
| `AggregateEvolverGeneratorTests` | 40 | 19 | Boundary aggregates (7) are DCB, out of scope. EventProjection published types (8) are out of scope. `partial`, `required` and double-load (3) are C#-only. Aggregate-handler parameters and call sites (2) belong to Wolverine or are invisible to KSP. #2's rule is implemented and exercised by the cart tests. |
| `EvolveWithInheritedConventionalMethodsTests` | 11 | 11 | – (the event sets are declared, not scanned) |
| `ShouldDeleteCompositionTests` | 4 | 4 | – (`DeleteEvent<T>()` → `@DeleteOn`) |
| `EventConstructorWithShouldDeleteTests` | 3 | 3 | – |
| `NonPublicHandlerDiagnosticTests` | 23 | 16 | The `protected internal` / `private protected` modifiers (2) and partial splits (2) are C#-only. Boundary (1) is DCB. EventProjection (2) is out of scope. |
| `NonPublicConstructorAccessorTests` | 10 | 7 | The C#-only modifiers (2) and partial member injection (1) |
| `StringIdentityConstructorTests` | 12 | 11 (+2) | The enum in an `Evolve` body (1) is body scanning. Two parameter types (`List`, `UUID`) were added. |
| `RequiredMemberConstructionTests` | 4 | 3 | `[SetsRequiredMembers]` (1) is C#-only |
| `RequiredMemberInitializerTests` | 2 | 1 | The C# `required` compile case (1) |
| `OwnDispatchOverrideTests` | 5 | 4 | EventProjection `ApplyAsync` (1) is out of scope |
| `EvolverInstanceBindingTests` | 2 | 1 | Double-load (1) is Roslyn-only |
| `PartialRequirementTests` | 8 | 3 | `partial` member injection (5) is C#-only |
| `UnnameableAggregateShapeTests` | 15 | 9 | The C#-only modifiers (2), call sites (3) and partial injection (1) |
| `ValueTypeAggregateDiagnosticTests` | 9 | 4 | Call-site and aggregate-parameter locations (4), and `record class` (1) |
| `MultipleAggregateParameterTests` | 3 | 0 | Aggregate-handler parameters are Wolverine's layer, not this one |
| `EvolveBodyTypePatternTests` | 9 | 0 | Body scanning; replaced by Q4's declared event sets (3 JVM tests) |

The .NET suite asserts substrings of generated C#. The ports assert **behaviour** instead: each snippet folds events
through the generated evolver in a `scenario()` and returns what it saw. They also assert the diagnostics: ID,
message, and the line for JFXEVT009.

**Deliberate JVM differences** (each covered by a test):

1. **Kotlin `internal` and Java package-private handlers are callable** from the generated evolver (same module, same
   package). They are dispatched, not reported as JFXEVT009. Only `private` and `protected` are reported.
2. **No uninitialized objects.** .NET builds an aggregate with no parameterless constructor through
   `GetUninitializedObject` and applies to it. The JVM never does:
   - an aggregate that can never be created (no create of any kind, no no-arg constructor) is a **build error**
     (CSJVM002);
   - one that has a create, but receives an apply-only event first, fails at runtime with
     `"<Event> arrived before any event that creates <Aggregate>"`.
3. **A public handler-named method with an unusable shape is a build error** (CSJVM001, below). .NET drops it
   silently.
4. **An open generic self-aggregating type** gets JFXEVT008, as on .NET. A projection over a closed form
   (`SingleStreamProjection<Agg<Int>, …>`) is generated with its type arguments. A nested non-inner class inside a
   generic outer class is nameable in Kotlin, so it is generated (on .NET it is a warning).
5. **An evolver is `internal` when its projection or aggregate is internal**, so Kotlin's exposure rules hold.

## Q2: Java users. **Pass both ways**

- **Plain `javac`, no KSP, no Kotlin.** `jasperfx-javac-it` applies only Gradle's `java` plugin. Its runtime
  classpath is `projections.jar` plus JUnit, and a build task fails if any `kotlin*` jar appears. A Java projection
  overrides `evolve` with a `switch` over a sealed interface, and the store reads the event set from the class file
  (`Class.getPermittedSubclasses`). Deletion (return `null`), `@Handles`, and the "neither, so every event" fallback
  are covered by 4 tests.
- **Java under KSP in a Gradle build.** Java aggregates (`JavaLedger`, `NestedLedger`) with static `create`,
  `apply`, `shouldDelete`, top-level and nested record events get generated evolvers. They are covered by Gradle
  subjects and two kctfork tests that mix Java and Kotlin sources.
- **A first Gradle build failed on nested Java record accessors.** KSP reported "Unresolved reference 'opening'".
  Explained later (#7): the same Java errors reappear whenever the processor reports any error of its own first.
  They are a knock-on effect of a failed KSP round, not a limitation with nested records, which pass in Gradle and
  under kctfork.

## Q3: runtime discovery. **Measured as an option, not needed**

| dispatch, one event per op, mutable aggregate (JMH `-prof gc`) | ns/op | B/op |
|---|---|---|
| hand-written `when` (static call) | 1.57 ± 0.02 | **0** |
| explicit `evolve` through the `Evolvers` adapter (the Java path's shape) | 1.76 ± 0.06 | **0** |
| **KSP-generated evolver** | 2.09 ± 0.03 | **0** |
| runtime discovery: reflection once, then a `LambdaMetafactory` `BiConsumer` looked up through a `ClassValue` | 2.83 ± 0.05 | **0** |

All four allocate nothing per event. The generated code has the same structure as the hand-written one (above); the
remaining ~0.5 ns is the interface call and the separate delete check *(inferred)*. Runtime discovery is about 35%
slower than generated dispatch, so it misses the plan's "within noise" bar. It would also need GraalVM reachability
metadata. With the Java path being explicit `evolve`, there is no reason to build it.

## Q4: body scanning is unnecessary. **Pass, no compiler plugin**

.NET reads an explicit `Evolve`'s body (`switch` cases, `is` patterns) to learn which events it handles, so the store
can filter what it loads. On the JVM the event set is **declared**, in this order:

1. **A sealed parameter type.** `fun evolve(e: ShipEvent)` gets the sealed leaves, recursively. KSP reads them at
   compile time with `getSealedSubclasses()`; the runtime reads them with `Class.getPermittedSubclasses()`. Both
   Kotlin and Java `sealed` record them in the class file.
2. **`@Handles(A::class, B::class)`**, on the class or on the `evolve` method.
3. **Neither:** a catch-all. Every event reaches it and the store cannot filter. The processor says so at info level
   (CSJVM003).

The routing rules from `EvolveWithInheritedConventionalMethodsTests` are ported unchanged, with declarations in place
of scanning: an inherited handler first, then `evolve` when it also takes the type or is a catch-all. So is the rule
that methods a type declares itself are left to its `evolve`.

A body scanner also has two weaknesses that declarations avoid *(inferred)*:
- it misses a type handled in a helper method;
- it can be fooled by a type that is merely named in the body.

A K2 compiler plugin was therefore not built: nothing showed it was needed.

## Q5: errors as good as .NET's. **Pass, and stricter**

Every rule is a KSP diagnostic located on the declaration. The build fails on errors.

| Bad declaration | Result |
|---|---|
| A non-public handler (`private` / `protected`) | JFXEVT009 warning, with .NET's exact message and remedy, on the method's line |
| An unknown parameter type (`apply(e: Bumped, retries: Int)`) | **CSJVM001 error**: "'Agg.apply' is named like a projection handler but has an unsupported parameter 'retries: Int'. Fix the signature, or mark it @Ignore if it is not a handler." (.NET: silently not a handler) |
| `shouldDelete` not returning `Boolean` | CSJVM001 error (.NET: silently ignored) |
| `apply` returning something other than `Unit` or the aggregate | CSJVM001 error (.NET: not checked) |
| An instance `create` on the aggregate | CSJVM001 error |
| A primitive, `String`, enum, collection or JDK type as the event | CSJVM001 error |
| An aggregate that can never be created | CSJVM002 error |
| A value-class aggregate | JFXEVT020 error |
| `@Aggregate` with nothing to fold events with | JFXEVT007 error |
| A private / protected / inner / open-generic type | JFXEVT008 warning, nothing generated |
| "Wrong parameter order" | Not an error: either order is accepted, as on .NET (tested) |

`@Ignore` turns any handler-named method off.

## Q6: incremental builds and the IDE. **Works, coarse-grained**

- Every generated file is *isolating* (it depends on its own source file and its aggregate's). KSP's incremental mode
  is on by default.
- **Changing one Kotlin file regenerated every Kotlin-file evolver in the module (6 of 8).** Changing one Java file
  regenerated those 6 plus the changed file's, and left the other Java aggregate's evolver alone. `kspKotlin` took
  0.7 s after the change.
- So the invalidation is wider than the declared dependencies. The cause (KSP's lookup tracking across a package) was
  not investigated. With KSP's cost at under a second, it is not a problem at this size.
- The generated sources live in `build/generated/ksp/main/kotlin`, which the KSP Gradle plugin adds to the source set.
  The build compiles them, and the runtime tests load them. That an IDE indexes them is *(inferred: not opened in an
  IDE in this spike)*.

## For the project brief

- Change "Projections: `Evolve()` / `EvolveAsync()` only" to: **`evolve` / `evolveAsync` is the path everyone has, and
  the only one Java needs; Kotlin may also use conventional `create` / `apply` / `shouldDelete` through the KSP
  processor.**
- Name the three declarations that replace .NET's body and call-site scanning: `@Handles` (or a sealed event type),
  `@DeleteOn`, and `@Aggregate`.
- Two .NET behaviours are deliberately not carried over:
  - **uninitialized-object construction:** the JVM gives a build error, or a runtime error naming the event;
  - **silently dropping a malformed public handler:** the JVM gives a build error.

  Both are candidates for the "Better than Marten on .NET" list once someone agrees they are better rather than just
  different.

## Not done

- No `@Aggregate` handler-parameter discovery (Wolverine's `[WriteAggregate]`), no DCB boundary aggregates, no
  EventProjection / multi-stream projections. All are out of scope by plan.
- The async Java path is only the `evolveAsync` override on `SingleStreamProjection`. The processor accepts
  `CompletionStage`-returning Java handlers, but no Java async subject was written.
- No GraalVM native-image run. *(inferred)* The generated path needs one reflection entry per evolver (the
  `Class.forName` lookup).

# CritterStackOnTheJVM

[![CI](https://github.com/JasperFx/CritterStackOnTheJVM/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/JasperFx/CritterStackOnTheJVM/actions/workflows/ci.yml)

An exploratory port of the Critter Stack's storage layer (Marten, with the parts of JasperFx.Events and Weasel it
needs) to Kotlin on the JVM, on PostgreSQL. Nothing here is a product yet: the code is a set of spikes that answer
specific design questions with measurements.

## The spikes

| Spike | Question | Plan | Findings |
|---|---|---|---|
| 1. Batching and resiliency | Can pgJDBC send Marten's heterogeneous unit of work in one round trip, with Marten's retry semantics and no allocations of its own? | [plan](docs/spikes/01-batching-and-resiliency/spike_plan.md) | [findings](docs/spikes/01-batching-and-resiliency/FINDINGS.md) |
| 2. Transaction ownership | Owned transactions by default, with opt-in Spring joining: what is kept, what is lost, and how Spring Modulith fits | [plan](docs/spikes/02-transaction-ownership/spike_plan.md) | [findings](docs/spikes/02-transaction-ownership/FINDINGS.md) |
| 3. Conventional projections | Can Kotlin use Marten's `create` / `apply` / `shouldDelete` conventions through KSP, while Java keeps a plain explicit `evolve`? | [plan](docs/spikes/03-conventional-projections/spike_plan.md) | [findings](docs/spikes/03-conventional-projections/FINDINGS.md) |
| 4. Concurrency primitives | What are JasperFx's Blocks and .NET's `System.Threading.Channels` on the JVM: the JDK alone, coroutines or a library? | [issue #52](https://github.com/JasperFx/CritterStackOnTheJVM/issues/52) | [findings](docs/spikes/04-concurrency-primitives/FINDINGS.md) |

## Modules

Named in [issue #17](https://github.com/JasperFx/CritterStackOnTheJVM/issues/17), after the .NET packages. The Maven
group id is `net.jasperfx`, and every package sits under `net.jasperfx`.

| Module | Packages | Role |
|---|---|---|
| `jasperfx` | `net.jasperfx.events`, `net.jasperfx.projections`, `net.jasperfx.blocks` | JasperFx / JasperFx.Events: the event model, the projection API and the blocks (`docs/jasperfx/BLOCKS.md`), pure Java |
| `jasperfx-kotlin`, `jasperfx-ksp` | the same, and `net.jasperfx.projections.ksp` | Kotlin additions, and the KSP processor for conventional projections |
| `weasel` | `net.jasperfx.weasel` | Weasel: low-level JDBC, the schema model and migrations |
| `marten` | `net.jasperfx.marten` | Marten: the event store and document database |
| `critterstack-spring` | `net.jasperfx.critterstack.spring` | the Spring Framework integration: transaction modes B and C, and mode C's `DocumentSession` for the current transaction |
| `critterstack-spring-modulith` | `net.jasperfx.critterstack.spring.modulith` | Spring Modulith: the session listener that publishes events, the publication fold-in and the event serializer |
| `critterstack-micrometer` | `net.jasperfx.critterstack.micrometer` | Micrometer: observations, Marten's metric names, trace context onto events (`docs/micrometer/README.md`) |
| `critterstack-spring-boot-starter`, `critterstack-spring-boot-autoconfigure` | `net.jasperfx.critterstack.spring.boot` | the Spring Boot 4 starter, with the `critterstack.*` properties (`docs/spring/README.md`); `critterstack-spring-boot-sample` is an application on it |
| `critterstack-spring-boot-starter-modulith` | none | the starter with Spring Modulith's JDBC registry; `critterstack-spring-boot-sample-modulith` is an application on it |

Planned: `wolverine-critterwatch` (the CritterWatch agent) and `wolverine` (the minimal Wolverine).

## Running them

```bash
docker compose up -d       # PostgreSQL latest and 15, plus Toxiproxy (ports 15432, 15433, 16432, 16433, 18474)
./gradlew :weasel:test :marten:test :spikes:test                           # spike 1 (weasel, marten) and spike 2 Q1, and the experiments
./gradlew :critterstack-spring:test :critterstack-spring-modulith:test    # the Spring and Spring Modulith modules (spike 2)
./gradlew :critterstack-spring-boot-autoconfigure:test :critterstack-spring-boot-sample:test # the Spring Boot starter
./gradlew modulithCompatibilityTest :critterstack-spring-boot-sample-modulith:test # the Spring Modulith starter
./gradlew :jasperfx:test :jasperfx-kotlin:test                             # the jasperfx event model (#7), no database
./gradlew :jasperfx-ksp:test :jasperfx-ksp-it:test :jasperfx-javac-it:test # spike 3, no database
./gradlew :spikes:jmh -Pjmh.includes=BlockBenchmark                        # spike 4, no database (its tests are in :spikes:test)
./gradlew :spikes:jmh :jasperfx-ksp-it:jmh                                 # the JMH benchmarks
./gradlew databaseLayerTest modulesTest -PskipDisruptive                   # every module's tests (add -Dspike.pg=15 for PostgreSQL 15)
./gradlew localGate                                                        # what every push is checked with: the SQL gate and the above on both versions
```

JDK 25 is required (Gradle toolchain). See [`CLAUDE.md`](CLAUDE.md) for every option, and for the tests that restart
or disconnect containers.

## Docs

- [`docs/feasibility/`](docs/feasibility/): the [port feasibility report](docs/feasibility/report.md) and its research notes.
- [`docs/spikes/`](docs/spikes/): each spike's plan, its inputs and its findings.
- [`docs/research/outbox-mechanics/`](docs/research/outbox-mechanics/): Wolverine's outbox compared with
  namastack-outbox and Spring Modulith ([synthesis](docs/research/outbox-mechanics/outbox_comparison.html)).

## License

MIT, see [LICENSE](LICENSE).

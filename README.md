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

## Running them

```bash
docker compose up -d       # PostgreSQL latest and 15, plus Toxiproxy (ports 15432, 15433, 16432, 16433, 18474)
./gradlew :weasel:test :storage:test :spikes:test               # spike 1 (weasel, storage) and spike 2 Q1, and the experiments
./gradlew :spring:test                                          # the Spring module (spike 2)
./gradlew :core:test :core-kotlin:test                          # the core event model (#7), no database
./gradlew :core-ksp:test :core-ksp-it:test :core-javac-it:test  # spike 3, no database
./gradlew :spikes:jmh :core-ksp-it:jmh                          # the JMH benchmarks
./gradlew databaseLayerTest modulesTest -PskipDisruptive         # what CI runs (add -Dspike.pg=15 for PostgreSQL 15)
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

# JVM landscape: event stores, PostgreSQL document stores, CQRS / command-handling frameworks (as of 2026-11-25)

Method note for the report writer. Repository facts (stars, last push, licence, archived flag, creation date) were read from the public GitHub search API and release feeds on 2026-11-25 and are cited to the repository URL. Documentation facts were read through a summarising fetch, so quoted sentences are as the fetch returned them and should be treated as close paraphrase unless they are short. Licence texts, `EventStorageEngine`, fmodel's repository interfaces and the Essentials READMEs were read raw. Maven Central's search index returned stale "latest" versions (for example FactCast 0.9.7 and Axon 5.0.0-M1), so version and date facts use GitHub releases instead. Anything not confirmed from a primary source is in a Gaps list, not in Cited Findings.

## 1. Is there already a "Marten for the JVM" (document store + event store + projections, as a library, on plain PostgreSQL)?

### Takeaway
No project matches Marten's combination at Marten's maturity. The only library with the same shape (PostgreSQL event store with in-transaction and async subscriptions, a JSONB document database, durable queues, inbox/outbox and a shared unit of work) is Trustworks **Essentials**, which is Apache-2.0 and actively released but self-labelled work in progress, has almost no community (2 GitHub stars) and has no DCB. The nearest thing in capability on the event side alone is AxonIQ's **commercial** `PostgresqlEventStorageEngine` (DCB on plain PostgreSQL 16+), which has no document side and needs a paid licence in production.

### Cited Findings
- Marten for reference: 3,472 stars, MIT, last push 2026-11-24 — [JasperFx/marten](https://github.com/JasperFx/marten).
- Essentials is "a set of Java version 17 (and later) building blocks"; the original Cloud Create repository was archived on 2025-07-04 and development moved to Trustworks on 2025-05-08, with package names changing from `dk.cloudcreate` to `dk.trustworks` — [cloudcreate-dk/essentials-project](https://github.com/cloudcreate-dk/essentials-project).
- Essentials is Apache-2.0; the current repository shows 943 commits, 2 stars, 3 forks, 2 open issues; releases: 0.61.0 "supporting Spring Boot 4.1.*" (2026-11-23), 0.60.1 (2026-10-28), 0.60.0 (2026-10-07), 0.50.0 "supporting Spring Boot 4.0.*" (2026-08-24); README states "This library is WORK-IN-PROGRESS" while also describing "Production-ready infrastructure patterns" — [trustworksdk/essentials-project](https://github.com/trustworksdk/essentials-project), [releases](https://github.com/trustworksdk/essentials-project/releases).
- Essentials components: `postgresql-event-store` (aggregate types and streams, optimistic concurrency, per-aggregate and per-aggregate-type global ordering, gap detection, multitenancy, four subscription kinds: asynchronous, exclusive asynchronous via a fenced lock, in-transaction, exclusive in-transaction), `EventProcessor` / `InTransactionEventProcessor` / `ViewEventProcessor`, `eventsourced-aggregates` (AggregateRoot, Deciders, Evolvers, snapshot repositories), `kotlin-eventsourcing`, `postgresql-document-db`, `postgresql-queue` (DurableQueues with redelivery and dead-letter), Inbox/Outbox, `PostgresqlFencedLockManager`, `DurableLocalCommandBus`, and a `UnitOfWork` where "All component operations (queues, locks, events) can participate in the same transaction"; Spring Boot starters and an admin HTTP API — [Essentials components README](https://github.com/trustworksdk/essentials-project/blob/main/components/README.md).
- Essentials in-transaction subscriptions "process events within the same database transaction that appends the events" and "do not support replay"; asynchronous subscriptions persist a resume point (last processed `GlobalEventOrder`) on a timer; a `SubscriptionErrorPolicy.stop()` halts at the failed event without skipping — [postgresql-event-store README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-event-store/README.md).
- Essentials gap handling: `PostgresqlEventStreamGapHandler` "tracks transient and permanent gaps"; the README states out-of-order delivery by `GlobalEventOrder` "is expected" because "The consistency boundary is per-aggregate, not global" — [postgresql-event-store README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-event-store/README.md).
- Essentials `postgresql-document-db`: "A Kotlin-based Document Database built on PostgreSQL JSONB, providing flexible JSON storage with type-safe queries, optimistic locking, and automatic schema management"; queries use Kotlin property references (`Order::personName eq "John Doe"`, nested via `then`, operators eq/lt/lte/gt/gte/like, and/or, ordering, pagination), `@Indexed` properties, `VersionedEntity`; built on JDBI and Jackson; labelled "WORK-IN-PROGRESS" — [postgresql-document-db README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-document-db/README.md).
- Essentials warns that table, column, index and property names are concatenated into SQL: "Validation is a defense layer, not a security guarantee" — [postgresql-document-db README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-document-db/README.md).
- The Essentials top-level page does not mention DCB or tags — [trustworksdk/essentials-project](https://github.com/trustworksdk/essentials-project).
- Axoniq Framework ships `PostgresqlEventStorageEngine` ("Stores events directly in a PostgreSQL 16+ database with full DCB support"), artifact `io.axoniq.framework:axoniq-postgresql`, creating "an `events` table, a `tags` table for DCB tag data, a `consistency_tags` table for concurrent-write safety, and an `events_monotonic_seq` sequence" on startup — [Axon 5.4 event infrastructure](https://docs.axoniq.io/axon-framework-reference/5.4/events/infrastructure/).
- In the official comparison, "DCB, PostgreSQL" is Axoniq Framework only (from 5.1.0); open-source Axon Framework has "Aggregate-based, JPA" storage and the "DCB Event Store API" but no DCB storage engine; "DCB, JPA" is "TBD" on both sides — [Axon Framework and Axoniq Framework comparison](https://docs.axoniq.io/axon-framework-reference/5.4/framework-comparison/).
- Cratis Chronicle has a Kotlin/Java client with a Spring Boot starter (`io.cratis:chronicle`, MIT, repository created 2026-06-10, 2 stars), but Chronicle is a separate server with "pluggable storage" (MongoDB default; PostgreSQL among the options) — [Cratis/Chronicle.Kotlin](https://github.com/Cratis/Chronicle.Kotlin), [Cratis/Chronicle](https://github.com/Cratis/Chronicle).
- A general web search for a Marten equivalent on the JVM returned only Marten itself, an early Kotlin project (eventk, version 0.0.2 on 2026-09-15, 10 stars, no licence file detected) and Cratis Chronicle — [eventk-dev/eventk](https://github.com/eventk-dev/eventk).
- The dcb.events library list includes, for the JVM: Axon Framework, Occurrent (Java and Kotlin DSLs), sliceworkz/eventstore (Java, PostgreSQL), FactStore (Kotlin) and two Scala projects; Marten is not listed — [dcb.events libraries](https://dcb.events/resources/libraries/).

### Inferences
- Closeness to Marten, by my reading: Essentials roughly 50 to 60 percent of the surface in shape (it has event store, doc store, in-transaction projections, async subscriptions with exclusive ownership, queues/outbox, tenant column, auto schema), but with none of Marten's depth in projections (no multi-stream, flat-table or composite projection types documented, no daemon with a high-water mark, no rebuild tooling documented), no DCB, and a much weaker query layer (six comparison operators versus a LINQ provider).
- Essentials' design explicitly accepts out-of-order delivery across aggregates, which is the opposite choice from Marten's high-water mark. A Marten port would differ in kind, not only in polish.
- The fact that the one same-shaped library has 2 stars after roughly four years (first repository created 2022-11-27) says either that the JVM market for this bundle is small, or that it was never marketed. The evidence cannot separate these.

### Gaps
- Who uses Essentials in production, and how many contributors it has, could not be established (the contributor list did not render; unauthenticated API quota ran out).
- Essentials' README mentions "polling and CDC" delivery; the CDC mechanism was not read.
- Whether `postgresql-document-db` writes join the same `UnitOfWork` as event appends is implied by the shared JDBI/UnitOfWork design but was not explicitly confirmed.
- No Reddit or Hacker News thread asking for "Marten for Java" was found; three differently phrased searches returned no forum threads at all.

## 2. PostgreSQL-backed event stores and event-sourcing libraries on the JVM

### Takeaway
The field is wide but splits into (a) two mature runtimes whose best features are now commercial (Axon, Akka), (b) one mature Apache-2.0 runtime that is actor-shaped and Scala-first (Pekko), (c) a server rather than a library (FactCast), and (d) a long tail of single-maintainer libraries, two of which do DCB on PostgreSQL (the commercial Axoniq engine and LGPL sliceworkz). Mortality is high: Lagom, Simple Source, Crabzilla, Message DB and the popular postgresql-event-sourcing reference are dead, dormant or archived.

### Cited Findings

**Axon Framework / Axoniq Framework**
- Repository moved to the AxonIQ organisation: 3,631 stars, Apache-2.0, 19,516 commits, last push 2026-11-25 — [AxonIQ/AxonFramework](https://github.com/AxonIQ/AxonFramework).
- Releases: 5.3.0 (2026-08-07), 5.4.0 (October 2026; the API reports 2026-10-12 and the feed 2026-10-22), 5.4.2 (2026-11-16); the commercial repository publishes matching `axoniq-5.4.x` tags on the same days — [Axon releases](https://github.com/AxonIQ/AxonFramework/releases), [AxonIQ/axoniq-framework](https://github.com/AxonIQ/axoniq-framework).
- Contributor count about 262 (GitHub API pagination) — [AxonIQ/AxonFramework](https://github.com/AxonIQ/AxonFramework).
- Licence split: "`org.axonframework` is Apache 2.0. No exceptions." and "`io.axoniq` is commercial"; "Commercial components are fully functional for evaluation and testing, but not for production use"; "Axoniq Framework is here and AF4 reached end of life" — [axoniq.io/open-source](https://www.axoniq.io/open-source).
- Axoniq Framework is "published under a commercial, source-available license"; "This repository does not accept external pull requests"; "you may modify the code for internal use only. You may not distribute the original or modified versions" — [AxonIQ/axoniq-framework README](https://github.com/AxonIQ/axoniq-framework).
- Feature split (5.4 docs). Open source: aggregate-based JPA event storage, DCB Event Store API, distributed command/query API (interfaces), token store API with JPA/JDBC, streaming event processors, Kotlin integration (5.1.0), Spring integration, test fixtures; snapshotting and upcasting are "Partial". Commercial only: Axon Server storage (aggregate-based and DCB), PostgreSQL DCB storage, sequenced dead-letter queue (API and JPA/JDBC), commands/queries via Axon Server and via Spring Cloud (5.4.0), distributed tracing (5.3.0), Workflows and durable execution, multi-tenancy (5.3.0), persistent-stream integration, Kafka integration (listed for 5.5.0), AMQP (TBD). "Aggregate-based, Mongo" is removed in 5; "Aggregate-based, JDBC" and "DCB, JPA" are TBD — [framework comparison](https://docs.axoniq.io/axon-framework-reference/5.4/framework-comparison/).
- 5.1 "marks the first release wherein the split between Axon Framework and Axoniq Framework is apparent"; 5.2 added message transformation (upcasting) and removed the OpenTelemetry extension from the open repository; "Workflows is now live with Axoniq Framework 5.4.0" — [Axon 5.3 major release notes](https://docs.axoniq.io/axon-framework-reference/5.3/release-notes/major-releases/).
- "The default Event Bus (and Event Store) is Axon Server"; the Axon Server engine is "Recommended for production use"; PostgreSQL is "the default storage engine when running without Axon Server"; the JPA engine "Does not support the Dynamic Consistency Boundary" and is "Useful when Axon Server is not available" — [Axon 5.3 event infrastructure](https://docs.axoniq.io/axon-framework-reference/5.3/events/infrastructure/).
- Pricing (page partly garbled in the fetch): Community (Axon Framework) free; Individual free, non-production only; Team from $150/month for under 20 employees or $10M ARR; Small business from $1,750/month for under 40 employees or $30M; Enterprise on request; framework features such as DCB and Postgres are "Available from Team upward — Not available as standalone purchases" — [axoniq.io/pricing](https://www.axoniq.io/pricing).
- AxonIQ's April 2026 announcement: Axon Framework remains Apache 2.0 "freely available, forever"; Dead-Letter Queue and Distributed Tracing move to the commercial version; DCB, Workflows and Durable Execution are named as commercial capabilities; 4.x gets "no new public patches or bugfixes" — [Axon Framework turns 15](https://www.axoniq.io/blog/axon-framework-turns-15). Note the tension with the comparison table, where the DCB *API* is open source and only DCB *storage* is commercial.
- Community reaction on AxonIQ's forum (April 2026): a user asked whether DLQ and OpenTelemetry now need a paid licence; staff answered "This will require an active subscription" for the DLQ and that the OpenTelemetry integration will be part of Axoniq Framework; another user objected that paid observability undermines the open framework; staff defined tiers as Team (under 20 employees or $10M ARR) and Small Business (under 40 employees or $30M) — [discuss.axoniq.io thread](https://discuss.axoniq.io/t/questions-relating-to-axon-framework-turns-15-blog-post/6677).
- The old Kotlin extension repository is archived (46 stars) and Kotlin support moved into the main framework in 5.1 — [AxonFramework/extension-kotlin](https://github.com/AxonFramework/extension-kotlin), [release notes](https://docs.axoniq.io/axon-framework-reference/5.3/release-notes/major-releases/).
- Already established in the earlier local report and not re-verified here: Axon 5 dropped sagas and deadline managers in favour of commercial Workflows; segments with live split/merge; the JPA engine drops a gap after 60 seconds or 10,000 sequence numbers — [earlier report's sources: saga migration guide](https://docs.axoniq.io/axon-framework-reference/5.3/migration/paths/sagas/), [Axon JPA engine builder](https://apidocs.axoniq.io/4.13/org/axonframework/eventsourcing/eventstore/jpa/JpaEventStorageEngine.Builder.html).

**Akka Persistence / Projections and Akka SDK (Kalix successor)**
- akka-persistence-r2dbc v1.4.1 (2026-11-19) and akka-projection v1.7.1 (2026-11-19) are under Business Source License 1.1, licensor Lightbend — [akka-persistence-r2dbc LICENSE](https://github.com/akka/akka-persistence-r2dbc/blob/main/LICENSE), [akka-projection releases](https://github.com/akka/akka-projection/releases).
- Each BSL-licensed Akka version converts to Apache 2.0 three years after release; production use requires a commercial licence — [Akka BSL licence page](https://akka.io/bsl/license).
- Akka SDK: v3.7.3 (2026-11-23), 30 stars, repository created 2024-11-19 — [akka/akka-sdk](https://github.com/akka/akka-sdk). Akka's pricing page lists per-core pricing and says free for "OSS, academia, startups, and pre-prod" (as summarised by search; eligibility criteria not stated) — [akka.io/pricing](https://akka.io/pricing).

**Apache Pekko**
- Pekko core: 1,674 stars, Apache-2.0, v2.0.0 released 2026-11-05 (v2.1.0-M0 on 2026-11-11) — [apache/pekko](https://github.com/apache/pekko).
- pekko-persistence-r2dbc: v1.2.0 (2026-06-26), 21 stars; pekko-persistence-jdbc: v1.4.0 and v2.0.0-RC1 (2026-11-19), 27 stars; pekko-projection: v1.1.0 (2025-02-24) with v2.0.0-M0 (2025-09-27) and commits on 2026-11-25, 27 stars — [pekko-persistence-r2dbc](https://github.com/apache/pekko-persistence-r2dbc), [pekko-persistence-jdbc](https://github.com/apache/pekko-persistence-jdbc), [pekko-projection](https://github.com/apache/pekko-projection).
- pekko-projection-r2dbc 1.2.0 supports "postgres, yugabyte or mysql", `eventsBySlices` with 1,024 slices, exactly-once handlers where the offset is stored in the same transaction as the handler, at-least-once and grouped handlers, and is not marked experimental — [Pekko R2DBC projection docs](https://pekko.apache.org/docs/pekko-persistence-r2dbc/current/projection.html). This partly resolves the earlier report's "unverified" note about Pekko lacking Akka's slice features.

**FactCast**
- "a 'good enough' event store using PostgreSQL for persistence, and offers remoting via GRPC"; README still says "This project is not yet ready for primetime" — [factcast README](https://github.com/factcast/factcast).
- 47 stars, Apache-2.0, about 49 contributors, releases 0.13.0 (2026-11-21), 0.12.7 (2026-11-17), 0.12.6 (2026-10-20) — [factcast/factcast](https://github.com/factcast/factcast), [releases](https://github.com/factcast/factcast/releases).
- Documentation covers a Fat Jar server, gRPC clients (Java, JS, CLI), a schema registry with validation and transformation, a server UI, and the high-level Factus API with projection types Snapshot, Aggregate, Managed, Managed (local), Subscribed, Subscribed (local), atomicity via Spring or Redis transactions, and optimistic locking — [FactCast docs landing page](https://docs.factcast.org/docs/latest/landing.html).

**Occurrent**
- 167 stars, Apache-2.0, about 10 contributors, releases 0.34.0 (2026-10-23), 0.33.0 (2026-08-16), 0.32.0 (2026-08-08) — [johanhaleby/occurrent](https://github.com/johanhaleby/occurrent).
- "There are currently two different datastores to choose from": MongoDB (native driver, Spring blocking, Spring reactive) and in-memory; no PostgreSQL, JPA or JDBC store — [Occurrent: choosing an event store](https://occurrent.org/docs/stores/choosing-an-event-store/).
- DCB is "a capability layered on the same CloudEvent storage", opt-in per store (`EventStoreCapability` `STREAM`, `DCB` or both; "The default is `STREAM` only"), with `DcbEventStore.read/exists/count/append`, `DcbAppendCondition.failIfEventsMatch(criteria, consistencyToken)` and position-windowed reads added in 0.31.0 — [Occurrent DCB event store](https://occurrent.org/docs/layer-0/dcb-event-store/).
- Documentation sections exist for durable and catch-up subscriptions, competing consumers, checkpoint fencing, views, projections, snapshots, sagas, deciders, a Spring Boot starter with `@Projection`, `@Saga`, `@Snapshot`, and RabbitMQ/Kafka brokers — [Occurrent stores and infrastructure index](https://occurrent.org/docs/stores/).

**Thoth (MAIF)**
- "Event sourcing in java with vavr, akka stream and vertx reactive PG driver" (now on Pekko streams), jOOQ for queries; "Postgresql and kafka are the in production tested data stores"; "Transactional" projections updated in the same transaction as events and "Eventually consistent" projections consuming Kafka; "Events will be written in the database before being published in Kafka"; limitation "A single command can't currently modify multiple entities" — [MAIF/thoth](https://github.com/MAIF/thoth).
- 37 stars, Apache-2.0, v3.0.0 on 2026-06-02 (last push the same day) — [MAIF/thoth releases](https://github.com/MAIF/thoth/releases).

**Eventuate (Tram and Local)**
- Eventuate Tram: Apache-2.0 (LICENSE.md, copyright Eventuate, Inc.), 1,182 stars, last commit 2026-10-22 ("Migrate to the eventuate-common split"); GitHub release tags stop in 2017, so versions are published only to Maven — [eventuate-tram-core](https://github.com/eventuate-tram/eventuate-tram-core), [LICENSE.md](https://github.com/eventuate-tram/eventuate-tram-core/blob/master/LICENSE.md).
- Eventuate Local (the event-sourcing half): 818 stars, last commit 2026-10-22, release tags stop in 2017 — [eventuate-local](https://github.com/eventuate-local/eventuate-local).
- Maven Central's search index shows eventuate-tram 0.36.0.RELEASE (2025-03-14) and eventuate-client-java 0.43.0.RELEASE (2025-03-14) as newest; that index was stale for other projects, so treat as a lower bound — [Maven Central search](https://search.maven.org/search?q=g:io.eventuate.tram.core).

**Sliceworkz eventstore**
- "An event store for Java that implements the Dynamic Consistency Boundary (DCB) specification"; LGPL-3.0; Java 21; PostgreSQL 16+ with `btree_gin`, plus in-memory backends; LISTEN/NOTIFY, advisory locks for the DCB check, tag indexes; `AppendCriteria.of(query, reference)`; a `Projector` with batches of 500, named bookmarks and lag reporting; chained `@LegacyEvent` upcasters; idempotent appends; crypto-shredding; a shared compliance suite; self-described "Release candidate, on the way to a first stable release"; no Spring dependency — [sliceworkz/eventstore](https://github.com/sliceworkz/eventstore).
- 14 stars, repository created 2025-10-27, 593 commits, releases 0.14.0 (2026-11-20), 0.13.0 (2026-11-12) — [sliceworkz/eventstore releases](https://github.com/sliceworkz/eventstore/releases).

**Kotlin-first libraries**
- fmodel: "Functional, Algebraic and Reactive domain modeling with Kotlin (Multiplatform)"; Apache-2.0 (copyright Fraktalio D.O.O.); 293 stars; v3.7.0 (2025-12-03); most recent commits are dependency updates from January 2026; demos use Spring or Ktor with R2DBC and PostgreSQL — [fraktalio/fmodel](https://github.com/fraktalio/fmodel), [LICENSE.md](https://github.com/fraktalio/fmodel/blob/main/LICENSE.md).
- fstore-sql: a SQL-only PostgreSQL event store (tables `events`, `deciders`, `view`, `lock`; functions `append_event`, `get_events`, `stream_events`, `ack_event`, `nack_event`), optimistic locking via `previous_id`, each decider stream "an independent `kafka-like` partition", optional pg_cron/pg_net push; 53 stars, 43 commits, last push 2025-11-01, no releases; framed for "prototyping" — [fraktalio/fstore-sql](https://github.com/fraktalio/fstore-sql).
- Kestrel (Culture Amp): "A framework for building event-sourced, CQRS applications in Kotlin", aggregates as pure functions returning Arrow `Either<Error, List<Event>>`; 78 stars, Apache-2.0, last push 2026-09-08 — [cultureamp/kestrel](https://github.com/cultureamp/kestrel).
- Krescent: "a lightweight event sourcing library for Kotlin"; README lists KurrentDB as event source and MongoDB for projections and checkpoints, and the repository has `krescent-exposed` and `krescent-postgres` folders that the README does not describe; 10 stars, Apache-2.0, 0.1.3 (2026-07-15) — [helightdev/krescent](https://github.com/helightdev/krescent).
- FactStore: "A lightweight, Kotlin-first event store", DCB and stream-based, FoundationDB or in-memory only, Apache-2.0 with a note that the author "may offer alternative commercial licensing options for future versions"; "should not be used in production!" — [fact-store/factstore](https://github.com/fact-store/factstore).
- Crabzilla (Kotlin, Vert.x, PostgreSQL): 75 stars, Apache-2.0, "Yet another Event Sourcing experiment", last release v0.7.8 (2024-02-23) — [crabzilla/crabzilla](https://github.com/crabzilla/crabzilla).
- A GitHub search for Kotlin event-sourcing repositories above 40 stars returned no PostgreSQL event store library other than Kestrel and Crabzilla — [GitHub search](https://github.com/search?q=event+sourcing+language%3Akotlin+stars%3A%3E40&type=repositories).

**Server products with JVM clients (not PostgreSQL libraries)**
- KurrentDB Java client: 74 stars, Apache-2.0, v1.2.1 (2026-06-25); KurrentDB server has 5,890 stars and a non-OSI licence (GitHub reports no SPDX match) — [KurrentDB-Client-Java](https://github.com/kurrent-io/KurrentDB-Client-Java), [kurrent-io/KurrentDB](https://github.com/kurrent-io/KurrentDB).
- OpenCQRS: "lightweight open source Java framework for building applications based on the CQRS" pattern, "based on EventSourcingDB, a third-party event store"; Apache-2.0; 119 stars; 2.0.0 (2026-06-26); annotation model (`@CommandHandling`, `@StateRebuilding`, `@EventHandling`) with a Spring Boot starter and a test fixture; contact address at Digital Frontiers — [open-cqrs/opencqrs](https://github.com/open-cqrs/opencqrs).
- EventSourcingDB official Java client: MIT, 1 star, repository created 2026-10-07 — [thenativeweb/eventsourcingdb-client-java](https://github.com/thenativeweb/eventsourcingdb-client-java).
- Fluxzero Java SDK ("for building applications on Fluxzero, with support for Java and Kotlin"): Apache-2.0, 21 stars, created 2025-09-05 — [fluxzero-io/fluxzero-sdk-java](https://github.com/fluxzero-io/fluxzero-sdk-java).

**Dead, dormant or reference-only**
- eugene-khyst/postgresql-event-sourcing: 1,361 stars, Apache-2.0, **archived**, last push 2026-03-23; described as "A reference implementation of an event-sourced system that uses PostgreSQL as an event store built with Spring" (not a library) — [eugene-khyst/postgresql-event-sourcing](https://github.com/eugene-khyst/postgresql-event-sourcing).
- Lagom: 2,628 stars, last push 2023-08-14, last release tags 2021-2022 — [lagom/lagom](https://github.com/lagom/lagom). End of life July 2024 per the earlier report — [Lagom changelog](https://www.lagomframework.com/changelog-1.3.x.html).
- Simple Source (Kafka-based): 63 stars, last release 0.2.7 (2019-07-20), last push 2023-09-05 — [simplesourcing/simplesource](https://github.com/simplesourcing/simplesource).
- Message DB: 1,653 stars, MIT, last push 2024-04-13 — [message-db/message-db](https://github.com/message-db/message-db).
- Scala neighbours: Edomata (104 stars, Apache-2.0, v0.13.2 on 2026-11-11) and endless4s (106 stars, MIT) — [hnaderi/edomata](https://github.com/hnaderi/edomata), [endless4s/endless](https://github.com/endless4s/endless).

**Comparison table (facts above; "n/f" = not found in the sources read)**

| Project | Licence | Last release | Stars | Storage | Projections / subscriptions | DCB | Kotlin | Spring |
|---|---|---|---|---|---|---|---|---|
| Axon Framework (OSS) | Apache-2.0 | 5.4.2, 2026-11-16 | 3,631 | JPA aggregate-based; in-memory | Streaming processors, token stores (JPA/JDBC) | API only, no OSS storage | Built in since 5.1 | Yes |
| Axoniq Framework | Commercial, source-available | 5.4.2, 2026-11-16 | 10 | Axon Server; PostgreSQL 16+ | + DLQ, persistent streams, workflows | Yes (Postgres, Axon Server) | Same | Yes |
| Akka Persistence R2DBC / Projection | BSL 1.1 | 1.4.1 / 1.7.1, 2026-11-19 | 24 / 106 | Postgres via R2DBC | Slices, exactly-once offsets | n/f | Java/Scala API | n/f |
| Pekko Persistence R2DBC / Projection | Apache-2.0 | 1.2.0, 2026-06-26 | 21 / 27 | Postgres, Yugabyte, MySQL | Slices, exactly-once offsets | n/f | Java/Scala API | n/f |
| FactCast | Apache-2.0 | 0.13.0, 2026-11-21 | 47 | PostgreSQL behind a gRPC server | Factus projections | n/f | n/f | Spring TX support |
| Occurrent | Apache-2.0 | 0.34.0, 2026-10-23 | 167 | MongoDB, in-memory | Durable, catch-up, competing consumers | Yes (MongoDB) | DSLs | Starter |
| Essentials | Apache-2.0 | 0.61.0, 2026-11-23 | 2 | PostgreSQL (JDBI) | In-tx and async, exclusive via fenced lock | No | Module + Kotlin doc DB | Starters |
| Thoth | Apache-2.0 | 3.0.0, 2026-06-02 | 37 | PostgreSQL + Kafka | In-tx, and async via Kafka | n/f | n/f | n/f |
| Eventuate Tram / Local | Apache-2.0 | Maven only | 1,182 / 818 | MySQL, Postgres + broker | Via broker | n/f | n/f | Yes, also Micronaut, Quarkus |
| sliceworkz/eventstore | LGPL-3.0 | 0.14.0, 2026-11-20 | 14 | PostgreSQL 16+ | Projector with bookmarks | Yes | Java | None |
| fmodel | Apache-2.0 | 3.7.0, 2025-12-03 | 293 | None (SPI) | View / MaterializedView abstractions | No | Native, Flow | Demos |
| Kestrel | Apache-2.0 | n/f | 78 | PostgreSQL | n/f | n/f | Native | n/f |
| OpenCQRS | Apache-2.0 | 2.0.0, 2026-06-26 | 119 | EventSourcingDB | Event handlers | n/f | n/f | Starter |

### Inferences
- The two DCB-on-PostgreSQL implementations for the JVM are a paid module (Axoniq) and a year-old LGPL single-maintainer library (sliceworkz). An Apache/MIT DCB store on PostgreSQL with a real projection engine does not exist on the JVM today.
- "Library on plain PostgreSQL with managed async projections" is, in open source, only Pekko (actor model) and Essentials (tiny). Axon's open-source PostgreSQL story is the aggregate-only JPA engine.
- Star counts understate Pekko and Akka satellite repositories (most users star the core), and overstate archived reference projects.

### Gaps
- Message DB JVM clients: none found; not searched exhaustively.
- Kalix: only its successor, Akka SDK, was checked. Whether Akka SDK event-sourced entities can run self-managed on plain PostgreSQL was not established.
- FactCast: whether it can run embedded in-process, its Kotlin support, and whether any Factus projection runs in the fact-publishing transaction were not confirmed (deep documentation pages returned 404).
- Krescent's PostgreSQL/Exposed modules and Kestrel's projection model were not read in detail.
- Edomata's PostgreSQL backends and outbox are background knowledge, not verified here.
- Contributor counts for most small projects are unverified (API quota).
- EventSourcingDB's free tier is reported as 25,000 events by one secondary source and 10,000 by another; not resolved. jOOQ- or Exposed-based event store libraries: none of note found beyond Thoth (jOOQ) and Krescent (Exposed folder).

## 3. Document stores on PostgreSQL JSONB for the JVM

### Takeaway
There is no established JVM equivalent of Marten's document side. The mainstream answer is "a JSON column inside an ORM entity" (Hibernate `@JdbcTypeCode(SqlTypes.JSON)`, hypersistence-utils) or "speak MongoDB to a proxy" (FerretDB); dedicated "Postgres as a document DB" libraries exist but every one found has between 0 and 2 stars. The gap is real technically, but there is little visible demand.

### Cited Findings
- Hibernate 6+ maps JSON with `@JdbcTypeCode(SqlTypes.JSON)`, choosing JSONB on PostgreSQL and serialising through an available JSON library — [Thorben Janssen](https://thorben-janssen.com/?p=3224), [Hibernate forum](https://discourse.hibernate.org/t/mapping-jsonb-postgres-in-6-2-3-final/8431).
- A DZone article states Hibernate 7 has better support for JSON modification functions and that this will not be back-ported to 6 (secondary source) — [DZone](https://dzone.com/articles/modify-json-data-in-postgres-and-hibernate).
- hypersistence-utils (JSON and other Hibernate types): 2,671 stars, Apache-2.0, last push 2026-11-03 — [vladmihalcea/hypersistence-utils](https://github.com/vladmihalcea/hypersistence-utils).
- Kotlin SQL libraries (general-purpose, not document stores): Exposed 9,304 stars, Ktorm 2,341 stars (last push 2026-06-20), Komapper 344 stars, all Apache-2.0 — [JetBrains/Exposed](https://github.com/JetBrains/Exposed), [kotlin-orm/ktorm](https://github.com/kotlin-orm/ktorm), [komapper/komapper](https://github.com/komapper/komapper).
- The third-party jOOQ JSON operator library says "Unfortunately, I no longer use jOOQ or jooq-postgresql-json" — [t9t/jooq-postgresql-json](https://github.com/t9t/jooq-postgresql-json).
- FerretDB: 11,115 stars, Apache-2.0, Go; version 2.0 moved to Microsoft's DocumentDB PostgreSQL extension as the engine; it is a proxy that "converts MongoDB 5.0+ wire protocol queries to SQL" — [FerretDB/FerretDB](https://github.com/FerretDB/FerretDB), [InfoQ](https://www.infoq.com/news/2025/02/ferretdb-documentdb). A 2025 tutorial used `mongodb-driver-sync` against it — [Instaclustr](https://www.instaclustr.com/blog/ferretdb-with-postgresql/).
- Dedicated libraries found: Essentials `postgresql-document-db` (Kotlin, see section 1); liflig-document-store (Kotlin, JDBI, repository pattern with optimistic locking, 0 stars, Apache-2.0, last push 2026-11-02) — [capralifecycle/liflig-document-store](https://github.com/capralifecycle/liflig-document-store); pg-docstore (Kotlin, MIT, 0 stars, last push 2026-11-23) — [formation-res/pg-docstore](https://github.com/formation-res/pg-docstore); pgdoc-java (0 stars, last push 2021-10-06) — [pgdoc/pgdoc-java](https://github.com/pgdoc/pgdoc-java); PgJson (Java 25, MIT, 0 stars, created 2026-03-10) — [DeltaTango/pgjson](https://github.com/DeltaTango/pgjson); Bit Badger "documents" for Java/Kotlin on PostgreSQL and SQLite — [bitbadger documents](https://git.bitbadger.solutions/bit-badger/solutions.bitbadger.documents).

### Inferences
- Feature-wise the gap against Marten's document store is large: none of the found libraries documents sessions with identity map and dirty tracking, compiled queries, includes, soft deletes, document-level multi-tenancy, or self-managed migrations with computed/GIN indexes. Essentials comes closest with typed property-reference queries, indexes, optimistic locking and auto schema.
- Demand looks weak. JVM teams that want documents use MongoDB with Spring Data MongoDB, and teams on PostgreSQL already have JPA/Hibernate, jOOQ or Exposed with a JSON column. Zero-star dedicated libraries after years are the evidence, with the caveat that none had marketing or a known maintainer behind it.
- For a Marten port, the document store is therefore more valuable as the place projections land (the read-model store that makes inline and async projections cheap) than as a standalone selling point.

### Gaps
- Spring Data JDBC / Spring Data Relational native JSONB support was not confirmed from primary docs (the usual approach is custom converters; unverified).
- First-party jOOQ JSON/JSONB function coverage by edition, Exposed's `json`/`jsonb` column functions, Komapper, Ktorm and SQLDelight JSON support were not verified from primary docs.
- Spring Data MongoDB or KMongo compatibility with FerretDB 2.x was not confirmed.
- No survey or forum evidence on whether JVM developers want a Postgres document store was found.

## 4. Command-handling frameworks with an aggregate-handler / Decider workflow, and their storage SPIs

### Takeaway
Three open-source candidates could host a new PostgreSQL event store behind a documented seam: Axon Framework 5 (`EventStorageEngine`, small but marked `@Internal`, and a custom DCB engine would compete with a paid AxonIQ module), Occurrent (a set of `EventStore` interfaces with a published conformance kit, and no PostgreSQL store today), and fmodel (a two-method `EventRepository`, but it is a modelling library, not a runtime). None of them commits events and outgoing messages in one PostgreSQL transaction the way Wolverine's aggregate handler workflow does.

### Cited Findings

**Axon Framework 5**
- A stateful command handler is "a plain class": `@CommandHandler void handle(RenameCourse command, @InjectEntity Course course, EventAppender eventAppender)`; `@InjectEntity` tells Axon to "load the Course entity before invoking this handler"; events are appended imperatively via `eventAppender.append(...)`; state is rebuilt by `@EventSourcingHandler` methods on an `@EventSourcedEntity(tagKey = "courseId")` class with an `@EntityCreator`; several `@InjectEntity` parameters may be declared — [Axon 5.3 stateful command handlers](https://docs.axoniq.io/axon-framework-reference/5.3/commands/entities/stateful-command-handler/).
- From 5.3 a missing `@InjectEntity` throws `EntityNotFoundException` unless the parameter is nullable (`State?` in Kotlin); 5.2 added declarative entity builders — [Axon 5.3 release notes](https://docs.axoniq.io/axon-framework-reference/5.3/release-notes/major-releases/).
- DCB concepts in the open API: events have "zero to N tags"; `AppendCondition`, `SourcingCondition` and `StreamingCondition` combine a criteria with a consistency marker, position or tracking token; "a consistency marker is a hard requirement" — [Axon 5.3 event store internals](https://docs.axoniq.io/axon-framework-reference/5.3/events/event-store-internals/).
- The storage SPI is `org.axonframework.eventsourcing.eventstore.EventStorageEngine`, annotated `@Internal`, with: `CompletableFuture<AppendTransaction<?>> appendEvents(AppendCondition, ProcessingContext, List<TaggedEventMessage<?>>)`, `MessageStream<EventMessage> source(SourcingCondition, ProcessingContext)`, `MessageStream<EventMessage> stream(StreamingCondition)`, `firstToken()`, `latestToken()`, `tokenAt(Instant)`, and a nested `AppendTransaction<R>` with `commit()`, `rollback()` and `afterCommit(R)` returning a `ConsistencyMarker` — [EventStorageEngine.java](https://github.com/AxonIQ/AxonFramework/blob/main/eventsourcing/src/main/java/org/axonframework/eventsourcing/eventstore/EventStorageEngine.java).
- An engine is swapped in with `EventSourcingConfigurer#registerEventStorageEngine`, "a shorthand to simply switching the event storage solution" — [Axon 5.3 event infrastructure](https://docs.axoniq.io/axon-framework-reference/5.3/events/infrastructure/).
- Events appended through the `EventAppender` are published when the processing context commits — [Axon 5.4 event infrastructure](https://docs.axoniq.io/axon-framework-reference/5.4/events/infrastructure/).
- Contribution terms: "we require that all contributors (digitally) sign a Contributor License Agreement"; components useful to others may be sent as pull requests — [Axon CONTRIBUTING.md](https://github.com/AxonIQ/AxonFramework/blob/main/CONTRIBUTING.md).

**Occurrent**
- `applicationService.execute(gameId, events -> WordGuessingGame.guessWord(events, guess))`: a function from the stream's events to new events; `GenericApplicationService` "takes an `EventStore` and a" `CloudEventConverter`; `ExecuteOptions` can name "which synchronous side effects to run after a successful write"; default retry on `WriteConditionNotFulfilledException` is exponential backoff 100 ms to 2 s, 5 retries; the docs point Decider users to a Deciders page — [Occurrent ApplicationService](https://occurrent.org/docs/layer-1/application-service/).
- Custom stores are held to "the same contract" by `occurrent-tck-eventstore-blocking` (since 0.32.0) and `occurrent-tck-eventstore-reactor`; a full store implements `EventStore`, `EventStoreQueries`, `EventStoreOperations`, `ReadEventStreamWithFilter`, `PositionOrderedReader` and `DcbEventStore`; capabilities `STREAM` and `DCB` are individually optional; an unsupported capability must throw `UnsupportedOperationException` ("Never answer with an empty result or a silent no-op"); positions must be unique and increasing but are "never asserted to be contiguous"; "A store that hands out no global position at all is a legitimate design too" — [Occurrent: your own event store](https://occurrent.org/docs/extending/your-own-event-store/).
- A second page covers testing your own subscription model — [Occurrent: your own subscription model](https://occurrent.org/docs/extending/your-own-subscription-model/).

**fmodel**
- `Decider<C, S, E>` has `decide`, `evolve` and `initialState`; `View<S, E>`; `Saga<AR, A>` with `react`; application-layer `EventSourcingAggregate`, `StateStoredAggregate`, `MaterializedView`, `SagaManager`; the domain module is "without additional dependencies"; an Arrow-based application module handles errors with `Either` — [fraktalio/fmodel](https://github.com/fraktalio/fmodel).
- The storage SPI is `interface EventRepository<C, E> { fun C.fetchEvents(): Flow<E>; fun Flow<E>.save(): Flow<E> }` and, for optimistic locking, `EventLockingRepository<C, E, V>` with `fetchEvents(): Flow<Pair<E, V>>` and `save(latestVersion: V?)` or `save(latestVersionProvider)` — [EventRepository.kt](https://github.com/fraktalio/fmodel/blob/main/application/src/commonMain/kotlin/com/fraktalio/fmodel/application/EventRepository.kt).
- fmodel also offers "orchestrating" aggregates that combine a Decider with a Saga (`EventSourcingOrchestratingAggregate`) — [EventSourcingAggregate.kt](https://github.com/fraktalio/fmodel/blob/main/application/src/commonMain/kotlin/com/fraktalio/fmodel/application/EventSourcingAggregate.kt).

**Pekko**
- A custom journal "extends `AsyncWriteJournal`" (`asyncWriteMessages`, `asyncDeleteMessagesTo`, `asyncReplayMessages`, `asyncReadHighestSequenceNr`); a snapshot store extends `SnapshotStore` (`loadAsync`, `saveAsync`, `deleteAsync`); `pekko-persistence-tck` provides `JournalSpec` and `SnapshotStoreSpec`, which the docs "highly recommend" — [Pekko persistence journals](https://pekko.apache.org/docs/pekko/current/persistence-journals.html).

**Others**
- OpenCQRS: `@CommandHandling` methods take a command and a `CommandEventPublisher`; `@StateRebuilding` methods rebuild state; bound to EventSourcingDB with no storage SPI described — [open-cqrs/opencqrs](https://github.com/open-cqrs/opencqrs).
- Kestrel: aggregates expose `create(command): Either<Error, Created>` and `update(command): Either<Error, List<Event>>` plus `updated(event)` — [cultureamp/kestrel](https://github.com/cultureamp/kestrel).
- Essentials: `AnnotatedCommandHandler` with `@CmdHandler`, `StatefulAggregateRepository`, Deciders and Evolvers, and a `DurableLocalCommandBus` — [Essentials components README](https://github.com/trustworksdk/essentials-project/blob/main/components/README.md).
- jMolecules: 1,572 stars, Apache-2.0, 2.0.1 (2025-11-20); an annotation and type vocabulary, not a runtime — [xmolecules/jmolecules](https://github.com/xmolecules/jmolecules).

### Inferences
- **Axon: what must be implemented.** A custom engine is one interface: conditional append with tags (returning a two-phase `AppendTransaction` and a `ConsistencyMarker`), criteria-based sourcing, criteria-based streaming from a `TrackingToken`, and three token factories. Token stores, processors, the entity model and Spring wiring are reused. My estimate is weeks, not months, for an aggregate-plus-DCB PostgreSQL engine if a Marten-style store already exists underneath; the cost is in matching Axon's `MessageStream`, `ProcessingContext` and token semantics, and in tracking an `@Internal` interface that may change between minors.
- **Axon: how AxonIQ would likely view it.** Unfavourably as an upstream contribution, tolerably as an independent Apache-2.0 extension. Evidence: PostgreSQL DCB storage is a named paid feature sold "from Team upward"; "DCB, JPA" has sat at TBD on both sides; the Mongo engine was removed rather than kept as a community extension; the commercial repository takes no external pull requests; and the SPI is marked internal. Nothing prevents a third party from shipping an engine against the Apache-2.0 interface, but it would directly undercut `axoniq-postgresql` and AxonIQ controls the interface. This is inference; no AxonIQ statement on third-party engines was found.
- **Axon is not a Decider framework as shipped.** Handlers append imperatively through `EventAppender` and entities are typically mutable classes; a pure `(command, state) -> events` adapter is easy to write on top, but it is not the documented style.
- **Occurrent is the best architectural fit and the most plausible upstream contribution.** Its application service is already `events -> events`, it documents Deciders, it has DCB in the interface set, it publishes a conformance kit specifically for third-party stores, and it has no PostgreSQL store. A PostgreSQL store would fill a hole instead of competing with a paid module. The work is six interfaces plus a subscription model with checkpoint storage; the TCK tolerating non-contiguous positions suits a sequence-based store. Risks: small bus factor (about 10 contributors, one principal author), pre-1.0 versioning with frequent breaking "Upgrading to 0.3x" notes, and CloudEvents as the mandatory envelope.
- **fmodel is the cheapest seam and the weakest runtime.** Two functions give a working event-sourced aggregate, and the Kotlin `Flow`/`suspend` style is idiomatic, but there is no bus, outbox, subscription engine or DCB, and activity since December 2025 is dependency bumps. It is better treated as an optional adapter than as the foundation.
- **Pekko** already has a first-party PostgreSQL journal with slices, so a new store adds little there; `EventSourcedBehavior` is an actor with in-memory state and cluster sharding, a different programming model from load-decide-append per command.
- **None of these does the outbox half.** Axon's commit publishes events to its own bus and its cross-service transports are commercial; Occurrent's side effects run "after a successful write"; fmodel has an `ActionPublisher` abstraction only. Events plus outgoing messages in one PostgreSQL transaction would have to come from the new store itself or from an outbox library (section 5), or from Spring Modulith (covered by another researcher).

### Gaps
- Axon's `@EventCriteriaBuilder` / multi-tag criteria declaration for DCB handlers was not found on the pages read.
- Whether Axon's open-source `SubscribingEventProcessor` runs handlers inside the appending transaction on the JPA engine in 5.x (which would give same-transaction projections) was not verified.
- Occurrent's Deciders page, its synchronous-subscription transaction semantics, and its governance/CLA were not read. No evidence either way on Occurrent accepting a large external feature.
- Eventuate Local's aggregate model and whether it has any storage SPI were not read; no SPI is advertised.
- jMolecules integrations with Axon or Spring Modulith were not verified from primary docs.

## 5. Transactional outbox / messaging on the JVM outside Spring Modulith

### Takeaway
Several maintained libraries write the outbox row in the application's own JDBC transaction: namastack-outbox (new, fast-growing, Kotlin, with a Modulith integration), gruelbox transaction-outbox, Eventuate Tram (needs a separate CDC relay and a broker), Essentials Inbox/Outbox, and SoftwareMill's new okapi. Debezium's outbox router is alive but is infrastructure, not a library. None is tied to an event store, so "append events and enqueue messages in one transaction" works with any of the in-transaction ones as long as the event store uses the same connection.

### Cited Findings
- namastack-outbox: "an open-source transactional outbox implementation for Spring Boot", Apache-2.0, Kotlin, 406 stars, created 2025-09-25, v2.0.0 on 2026-11-20 (v1.11.1 ten days earlier); JDBC and MongoDB; "Business data and its outbox record commit together"; "Strict ordering — preserve processing order for events sharing the same key"; "automatic partitioning and rebalancing across application instances"; at-least-once with retries; Kafka, RabbitMQ and AWS SNS; "Spring Modulith integration" for event externalization; no strict SemVer guarantee — [namastack/namastack-outbox](https://github.com/namastack/namastack-outbox), [releases](https://github.com/namastack/namastack-outbox/releases).
- gruelbox transaction-outbox: "Reliable eventual consistency for Microservices", Apache-2.0, 348 stars, last push 2026-11-11 — [gruelbox/transaction-outbox](https://github.com/gruelbox/transaction-outbox).
- okapi (SoftwareMill): "Reliable message delivery using the transactional outbox pattern for Kotlin", Apache-2.0, 15 stars, created 2026-03-23, last push 2026-11-25 — [softwaremill/okapi](https://github.com/softwaremill/okapi).
- tomorrow-one transactional-outbox (Kafka-specific): Apache-2.0, 30 stars, last push 2026-11-24 — [tomorrow-one/transactional-outbox](https://github.com/tomorrow-one/transactional-outbox).
- Eventuate Tram: "An message producer inserts events into an `OUTBOX` table as part of the ACID transaction that updates data"; "A separate message relay (a.k.a. Eventuate CDC service) publishes messages to the message broker", by transaction-log tailing ("currently implemented for MySQL and Postgres WAL") or polling; supports Spring Boot, Micronaut and Quarkus; sagas in a companion project (1,092 stars) — [eventuate-tram-core README](https://github.com/eventuate-tram/eventuate-tram-core), [eventuate-tram-sagas](https://github.com/eventuate-tram/eventuate-tram-sagas).
- Debezium: 13,379 stars, Apache-2.0; the outbox event router transforms inserts into an outbox table into messages keyed by `aggregateid` ("important for maintaining correct order in Kafka partitions"); Debezium Server is described as "Standalone, no Kafka required" and the Engine as "Debezium as a library inside your app"; a Quarkus outbox extension exists — [Debezium outbox event router](https://debezium.io/documentation/reference/stable/transformations/outbox-event-router.html), [debezium/debezium](https://github.com/debezium/debezium).
- Essentials: Inbox/Outbox where "Message and business data are committed together", on `DurableQueues` with redelivery and dead-letter, sharing the `UnitOfWork` with the event store — [Essentials components README](https://github.com/trustworksdk/essentials-project/blob/main/components/README.md).
- db-scheduler: 1,685 stars, Apache-2.0, v17.2.0 (2026-11-23) — [kagkarlsson/db-scheduler](https://github.com/kagkarlsson/db-scheduler).
- JobRunr: 3,114 stars, v9.0.5 (2026-11-17); joining an application transaction is documented under JobRunr Pro: "JobRunr Pro is able to join any ongoing transaction started by your preferred framework" — [jobrunr/jobrunr](https://github.com/jobrunr/jobrunr), [JobRunr Pro transactions](https://www.jobrunr.io/en/documentation/pro/transactions/).
- Axon: cross-process command and query transports (Axon Server, Spring Cloud) and the Kafka/AMQP integrations are in the commercial framework — [framework comparison](https://docs.axoniq.io/axon-framework-reference/5.4/framework-comparison/).
- Thoth: "Events will be written in the database before being published in Kafka" and "Publication in Kafka will be reattempted until it succeeds" — [MAIF/thoth](https://github.com/MAIF/thoth).

### Inferences
- Shares a PostgreSQL transaction with application writes, alive in November 2026: namastack-outbox, gruelbox, okapi, tomorrow-one (Kafka only), Eventuate Tram (write side), Essentials, and db-scheduler if scheduled on the same connection. Does not, or only commercially: JobRunr OSS (the join is a Pro feature), Debezium (it reads the log after commit; the insert is the application's own).
- namastack-outbox is the standout: about 400 stars in 14 months, two major versions, key-ordered partitioned processing across instances, and it positions itself as the production-grade back end for Spring Modulith's event externalization. It is the natural non-Modulith partner for a new store, and a natural integration target.
- Eventuate Tram is maintained (commits in October 2026) but looks like steady-state maintenance by one vendor, with an out-of-process relay that is heavier than a library poller.

### Gaps
- gruelbox's and okapi's ordering guarantees and clustering model were not read.
- JobRunr OSS licence (GitHub reports no SPDX match) and whether db-scheduler documents transactionally staged jobs were not confirmed from primary docs.
- namastack-outbox's supported Spring Boot versions, maintainer identity and contributor count were not established.

## 6. Openness to contribution of the top candidates

### Takeaway
Axon is the largest and most professionally run but is a single-vendor open-core project with a CLA and a commercial interest in exactly the storage feature a Marten port would bring. Occurrent and fmodel are permissive single-maintainer projects with no visible barrier and no visible capacity. Pekko is the only foundation-governed option.

### Cited Findings
- Axon Framework requires a CLA via cla-assistant, and invites pull requests for components "useful to include in the framework" — [CONTRIBUTING.md](https://github.com/AxonIQ/AxonFramework/blob/main/CONTRIBUTING.md). About 262 contributors, 190 open issues, 27 open pull requests — [AxonIQ/AxonFramework](https://github.com/AxonIQ/AxonFramework).
- The commercial Axoniq Framework repository "does not accept external pull requests" and "roadmap decisions are made internally" — [AxonIQ/axoniq-framework](https://github.com/AxonIQ/axoniq-framework).
- AxonIQ says it is "thinking carefully about how to recognize" company contributions, with no detail — [Axon Framework turns 15](https://www.axoniq.io/blog/axon-framework-turns-15).
- Apache Pekko is an Apache Software Foundation project under Apache-2.0 — [apache/pekko](https://github.com/apache/pekko).
- Occurrent: Apache-2.0, about 10 contributors, three releases between August and October 2026, and documentation written for third-party store authors — [johanhaleby/occurrent](https://github.com/johanhaleby/occurrent), [your own event store](https://occurrent.org/docs/extending/your-own-event-store/).
- fmodel: Apache-2.0, copyright Fraktalio D.O.O., a Code of Conduct but no contribution guide on the README — [fraktalio/fmodel](https://github.com/fraktalio/fmodel).
- OpenCQRS asks contributors "to get in touch before starting feature work" (as summarised) — [open-cqrs/opencqrs](https://github.com/open-cqrs/opencqrs).
- Essentials: no contributing guide or CLA mentioned; contributor rules exist only for its LLM documentation folder — [trustworksdk/essentials-project](https://github.com/trustworksdk/essentials-project).
- sliceworkz/eventstore is LGPL-3.0 — [sliceworkz/eventstore](https://github.com/sliceworkz/eventstore).

### Inferences
- Axon: responsive and well staffed, but a PostgreSQL DCB engine offered upstream would ask AxonIQ to open-source the equivalent of a paid module. Expect a polite decline or a request to keep it as an external extension. Smaller contributions (bug fixes, SPI stabilisation, Kotlin ergonomics) are realistic.
- Occurrent: the lowest-friction place to contribute a PostgreSQL store; the risk is review bandwidth and API churn, not policy.
- Pekko: ASF governance makes large contributions possible in principle, but the PostgreSQL plugins already exist and Scala is the working language, so the overlap with a Kotlin port is small.
- Essentials and sliceworkz are the only projects where contributing would mean improving a direct competitor; sliceworkz's LGPL makes code reuse into an MIT/Apache library awkward.

### Gaps
- No evidence was gathered on actual pull-request response times or on any of these projects accepting a large external feature. Occurrent, fmodel, Essentials and sliceworkz governance beyond the licence is unknown.

## 7. Where the JVM field is weaker than Marten, and where it is stronger

### Takeaway
The open-source JVM field is weaker than Marten in almost every area the brief lists (one unit of work for documents and events, first-class projection types, a gap-safe async daemon, self-managed schema, multi-tenancy, open DCB on PostgreSQL), mainly because the two runtimes that could match it have moved those features behind licences. It is stronger in per-key scaling and failure isolation (Axon segments and sequenced DLQ, Pekko/Akka slices and cluster sharding), in schema governance (FactCast's registry), in store conformance kits (Occurrent, Pekko, sliceworkz) and in ecosystem size.

### Cited Findings

**Weaker than Marten**
- Document + event store in one library: only Essentials, at work-in-progress status — [Essentials components README](https://github.com/trustworksdk/essentials-project/blob/main/components/README.md).
- Open-source DCB on PostgreSQL: Axon's is commercial ("DCB, PostgreSQL" Axoniq only); Occurrent's DCB is MongoDB only; FactStore's is FoundationDB; sliceworkz is LGPL and a release candidate — [framework comparison](https://docs.axoniq.io/axon-framework-reference/5.4/framework-comparison/), [Occurrent stores](https://occurrent.org/docs/stores/choosing-an-event-store/), [fact-store/factstore](https://github.com/fact-store/factstore), [sliceworkz/eventstore](https://github.com/sliceworkz/eventstore).
- Multi-tenancy: commercial only in Axon ("Multi-tenancy support" Axoniq 5.3.0); a tenant column with tenant-scoped queries in Essentials; no per-tenant partitioning found anywhere — [framework comparison](https://docs.axoniq.io/axon-framework-reference/5.4/framework-comparison/), [Essentials event store README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-event-store/README.md).
- Same-transaction projections exist in Essentials (in-transaction subscriptions, no replay) and Thoth ("Transactional" projections); Pekko projections are a separate process step with exactly-once offsets — [Essentials event store README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-event-store/README.md), [MAIF/thoth](https://github.com/MAIF/thoth), [Pekko R2DBC projection](https://pekko.apache.org/docs/pekko-persistence-r2dbc/current/projection.html).
- Gap handling: Essentials accepts out-of-order delivery across aggregates; Axon's JPA engine times a gap out after 60 seconds or 10,000 sequence numbers (earlier report) — [Essentials event store README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-event-store/README.md), [Axon JPA engine builder](https://apidocs.axoniq.io/4.13/org/axonframework/eventsourcing/eventstore/jpa/JpaEventStorageEngine.Builder.html).
- Open-source Axon lost features in 5.x: DLQ, distributed buses, tracing and multi-source streaming are commercial; sagas and deadline managers were replaced by commercial Workflows; snapshotting and upcasting are "Partial" in open source — [release notes](https://docs.axoniq.io/axon-framework-reference/5.3/release-notes/major-releases/), [framework comparison](https://docs.axoniq.io/axon-framework-reference/5.4/framework-comparison/).
- Aggregate handler workflow: Axon handlers append imperatively; Occurrent's side effects run "after a successful write"; no JVM framework read documents events plus outbox messages committed in one PostgreSQL transaction by the framework — [Axon stateful handlers](https://docs.axoniq.io/axon-framework-reference/5.3/commands/entities/stateful-command-handler/), [Occurrent ApplicationService](https://occurrent.org/docs/layer-1/application-service/).
- Schema self-management: present in Axoniq's PostgreSQL engine (creates its tables on startup) and Essentials' document DB ("Tables and indexes created automatically on startup") — [Axon 5.4 infrastructure](https://docs.axoniq.io/axon-framework-reference/5.4/events/infrastructure/), [Essentials document DB README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-document-db/README.md).

**Stronger than Marten**
- Per-key scaling: Pekko's 1,024 slices with ranges per projection instance; Axon segments with split/merge — [Pekko R2DBC projection](https://pekko.apache.org/docs/pekko-persistence-r2dbc/current/projection.html), [Axon 5.3 streaming processors](https://docs.axoniq.io/axon-framework-reference/5.3/events/event-processors/streaming/).
- Poison-event handling: Axon's `SequencedDeadLetterQueue` (now commercial) — [framework comparison](https://docs.axoniq.io/axon-framework-reference/5.4/framework-comparison/); Essentials' stop-at-failed-event policy with a Micrometer "stopped" gauge and self-resume — [Essentials event store README](https://github.com/trustworksdk/essentials-project/blob/main/components/postgresql-event-store/README.md).
- Exclusive processing with fencing tokens: Essentials' `FencedLockManager`, "Based on: Martin Kleppmann's fenced token pattern for preventing split-brain scenarios"; Occurrent documents "Checkpoint fencing" — [Essentials components README](https://github.com/trustworksdk/essentials-project/blob/main/components/README.md), [Occurrent docs index](https://occurrent.org/docs/stores/).
- Event schema governance: FactCast's schema registry, validation and transformation, plus a server UI — [FactCast docs](https://docs.factcast.org/docs/latest/landing.html).
- Conformance kits for third-party stores: Occurrent TCK, Pekko persistence TCK, sliceworkz's shared compliance suite — [Occurrent](https://occurrent.org/docs/extending/your-own-event-store/), [Pekko](https://pekko.apache.org/docs/pekko/current/persistence-journals.html), [sliceworkz](https://github.com/sliceworkz/eventstore).
- Process management and durable execution: Axoniq Workflows (commercial, 5.4.0), Occurrent sagas, Eventuate Tram sagas — [release notes](https://docs.axoniq.io/axon-framework-reference/5.3/release-notes/major-releases/), [Occurrent docs index](https://occurrent.org/docs/stores/), [eventuate-tram-sagas](https://github.com/eventuate-tram/eventuate-tram-sagas).
- Community scale: Axon 3,631 stars and about 262 contributors against Marten's 3,472 stars — [AxonIQ/AxonFramework](https://github.com/AxonIQ/AxonFramework), [JasperFx/marten](https://github.com/JasperFx/marten).
- Crypto-shredding built in: sliceworkz lists it as a feature — [sliceworkz/eventstore](https://github.com/sliceworkz/eventstore).

### Inferences
- The commercial observation in the earlier report now has a sharper JVM form: as of Axon 5.4, an open-source user on PostgreSQL gets aggregate-only JPA storage with no DLQ, no multi-tenancy, no tracing, no sagas and no DCB storage. That is the widest opening for an open-source Marten-class library the JVM has had since Akka's licence change in 2022.
- The opening is narrower than it looks for three reasons. Axon's paid tier starts at $150/month, cheap for most funded teams; Pekko covers the "free and scalable" niche for teams willing to use actors; and Spring Modulith plus an outbox library covers the "no event sourcing, just reliable events" majority.
- Multi-stream, flat-table and composite projections as declared types, with rebuild tooling, are absent from every JVM project read. This is the least contested part of Marten's surface.

### Gaps
- Tooling comparisons (Axoniq Platform/Console, FactCast UI, Essentials admin API) were not examined beyond their existence.
- No benchmarks or production-scale reports were gathered for any JVM project.
- Community sentiment on Reddit and Hacker News about event sourcing on the JVM, Axon 5 licensing or Akka licensing could not be retrieved; the only sentiment evidence is the AxonIQ forum thread.

## 8. Ranked shortlist

### Takeaway
Nearest competitor in shape is Essentials; nearest in capability is paid Axoniq-on-PostgreSQL. For command handling, Occurrent is the best fit to build on or contribute to, Axon the largest audience with the most vendor risk, and fmodel a cheap optional adapter. For storage, nothing is worth adopting wholesale: Essentials and sliceworkz are references, pekko-persistence-r2dbc is the proven schema to study.

### Cited Findings
(All facts are cited in sections 1 to 7; this section ranks them.)

**(1) Nearest competitors**
1. **Trustworks Essentials** (Apache-2.0, 0.61.0 on 2026-11-23): same shape as Marten, shallow depth, negligible adoption — [repo](https://github.com/trustworksdk/essentials-project).
2. **Axoniq Framework + `PostgresqlEventStorageEngine`** (commercial, 5.4.2): DCB on plain PostgreSQL, full Axon runtime, no document store, licence required in production — [docs](https://docs.axoniq.io/axon-framework-reference/5.4/events/infrastructure/).
3. **Axon Framework OSS + JPA engine** (Apache-2.0): mature, large community, aggregate-only, stripped of DLQ, multi-tenancy and DCB storage — [comparison](https://docs.axoniq.io/axon-framework-reference/5.4/framework-comparison/).
4. **Pekko Persistence R2DBC + Projections** (Apache-2.0): strongest open runtime on PostgreSQL, actor programming model — [docs](https://pekko.apache.org/docs/pekko-persistence-r2dbc/current/projection.html).
5. **FactCast** (Apache-2.0, 0.13.0): PostgreSQL event store as a gRPC server with Factus projections — [repo](https://github.com/factcast/factcast).
6. **sliceworkz/eventstore** (LGPL-3.0, 0.14.0): DCB on PostgreSQL as a plain Java library, one year old — [repo](https://github.com/sliceworkz/eventstore).
7. **Occurrent** (Apache-2.0, 0.34.0): closest in philosophy, MongoDB only — [repo](https://github.com/johanhaleby/occurrent).
8. **Thoth** (Apache-2.0, 3.0.0): PostgreSQL plus Kafka, in-transaction projections — [repo](https://github.com/MAIF/thoth).

**(2) Command-handling: build on or contribute to**
1. **Occurrent**: implement `EventStore`, `EventStoreQueries`, `EventStoreOperations`, `ReadEventStreamWithFilter`, `PositionOrderedReader`, `DcbEventStore`, verified by its TCK — [extending docs](https://occurrent.org/docs/extending/your-own-event-store/).
2. **Axon Framework 5 (open source)**: implement `EventStorageEngine` — [source](https://github.com/AxonIQ/AxonFramework/blob/main/eventsourcing/src/main/java/org/axonframework/eventsourcing/eventstore/EventStorageEngine.java).
3. **fmodel**: implement `EventRepository` / `EventLockingRepository` — [source](https://github.com/fraktalio/fmodel/blob/main/application/src/commonMain/kotlin/com/fraktalio/fmodel/application/EventRepository.kt).
4. **namastack-outbox** as the outbox partner, with or without Spring Modulith — [repo](https://github.com/namastack/namastack-outbox).
5. **Pekko `EventSourcedBehavior`**: `AsyncWriteJournal` + `SnapshotStore`; low value because a PostgreSQL plugin exists — [docs](https://pekko.apache.org/docs/pekko/current/persistence-journals.html).
6. Not candidates: OpenCQRS (bound to EventSourcingDB), jMolecules (vocabulary only), Eventuate (no SPI advertised), Akka (BSL).

**(3) Storage: build on**
1. **Essentials `postgresql-event-store` and `postgresql-document-db`** (Apache-2.0) as the closest existing code — [components](https://github.com/trustworksdk/essentials-project/blob/main/components/README.md).
2. **pekko-persistence-r2dbc** (Apache-2.0) for a proven slice-based schema and offset store — [repo](https://github.com/apache/pekko-persistence-r2dbc).
3. **sliceworkz/eventstore** for DCB-on-PostgreSQL technique (advisory locks, `btree_gin`, compliance suite); LGPL limits reuse — [repo](https://github.com/sliceworkz/eventstore).
4. **fstore-sql** (Apache-2.0) as a SQL-only reference — [repo](https://github.com/fraktalio/fstore-sql).
5. **Axon's `AggregateBasedJpaEventStorageEngine`** (Apache-2.0) as the baseline to beat — [docs](https://docs.axoniq.io/axon-framework-reference/5.3/events/infrastructure/).

### Inferences
- **Does a port fill a real gap?** Yes on the supply side: no Apache/MIT JVM library offers DCB-capable event storage on plain PostgreSQL with declared projection types, a gap-safe async daemon, multi-tenancy and a document store for read models. Demand is unproven: the one same-shaped library has no audience, the document-store half has no visible pull, and the mainstream JVM path is Spring Modulith or Axon.
- **Most defensible positioning** (my judgement): lead with the event store, projections and DCB; ship adapters so it plugs into frameworks people already use (an Occurrent store first, an Axon `EventStorageEngine` second, an fmodel repository as a small extra, namastack-outbox or Modulith for messaging) instead of asking JVM teams to adopt a new command framework.
- **Do not plan on adopting any existing storage code.** Essentials' JDBI base and string-concatenated identifiers, sliceworkz's LGPL, and Pekko's actor-coupled journal each rule out direct reuse; they are design references. Porting Marten's own schema and high-water-mark design is the lower-risk storage path.
- **Vendor risk ranking for the command side**: Axon highest (interface marked internal, direct conflict with a paid module, CLA), fmodel lowest technical risk but highest abandonment risk, Occurrent in between with the best strategic fit.

### Gaps
- The Spring Modulith assessment is out of scope here and would change the command-side ranking; where it integrates is noted only for namastack-outbox.
- No conversation with any maintainer was possible, so every "would they accept it" judgement is inference from licences, repository policies and published feature tables.

# Metrics, observations and trace context (`critterstack-micrometer`)

The module (`net.jasperfx.critterstack.micrometer`, issue
[#15](https://github.com/JasperFx/CritterStackOnTheJVM/issues/15)) connects a store to Micrometer. It depends on
`marten` and Micrometer and on no framework. Three types, each set on `StoreOptions` and each useful without the others:

| Type | Set with | Needs | Gives |
|---|---|---|---|
| `MicrometerStoreObserver` | `observer(...)` | `ObservationRegistry`, `MeterRegistry` | an observation (a timer and a span) for each command and each save; the size of each flush; Marten's `marten.fetch_for_writing.events_replayed`; counters of what fails outside a command |
| `EventAppendMetrics` | `listener(...)` | `MeterRegistry` | Marten's `marten.event.append` |
| `TraceContextCorrelationSource` | `correlationSource(...)` | Micrometer Tracing's `Tracer` | the current trace's ids on every session, and so on its events |

```java
StoreOptions.builder(dataSource)
    .observer(new MicrometerStoreObserver(observationRegistry, meterRegistry))
    .listener(new EventAppendMetrics(meterRegistry))
    .correlationSource(new TraceContextCorrelationSource(tracer))
    .events(e -> e.correlationIdEnabled(true).causationIdEnabled(true))
    .build();
```

**For the starter (#12).** The beans it needs are an `ObservationRegistry`, a `MeterRegistry` and, only where Micrometer
Tracing is on the classpath and has one, a `Tracer`. `micrometer-tracing` is an optional dependency of this module
(the feature variant `tracing`), and `TraceContextCorrelationSource` is the one class that touches it, so its bean
belongs in a configuration of its own guarded by `Tracer`'s class. A store has one observer, one correlation source and
any number of listeners: an application's own observer has to call this one.

## What is recorded

Marten 10.7.0's names are kept, `marten.` prefix included. Marten has no metric for a command or a flush, so the names
below other than `marten.event.append` and `marten.fetch_for_writing.events_replayed` are this module's, in the same
style.

| Name | Kind | Unit | Tags |
|---|---|---|---|
| `marten.event.append` | counter | `events` | `event.type`, `tenant.id` |
| `marten.fetch_for_writing.events_replayed` | distribution summary | `events` | `aggregate.type`, `fetch.plan` |
| `marten.command` | observation: a timer, and a span under a tracing handler | | `command.kind`, `command.outcome`, `command.attempts`, `transaction.mode`, `exception`, `store.name` |
| `marten.command.attempt.failed` | event of that observation, so a counter | | the same, as they were at the failure |
| `marten.flush.operations` | distribution summary | `operations` | `store.name`, `command.kind` |
| `marten.flush.round_trips` | distribution summary | `round_trips` | `store.name`, `command.kind` |
| `marten.hilo.prefetch_failures` | counter | `failures` | `store.name`, `sequence.name` |
| `marten.event.append_function_replaced` | counter | `migrations` | `store.name` |
| `marten.event.tombstones_failed` | counter | `events` | `store.name` |
| `marten.event.sequences_unfilled` | counter | `events` | `store.name` |

The tags of `marten.command`:

| Tag | Values |
|---|---|
| `command.kind` | `unit_of_work` (a session's `saveChanges()`), `command` (the command pipeline) |
| `command.outcome` | `committed`; `handed_over` (it returned, and somebody else has yet to end the transaction); `not_started`, `rolled_back`, `died_uncommitted`, `stale_snapshot`, `conflict`, `deterministic`, `unknown` (weasel's `Outcome` of the last failure); `none` |
| `command.attempts` | `1` to `9`, `10+`; `none` |
| `transaction.mode` | `owned` (the store commits: modes A and B, which an observer cannot tell apart, and a session that holds its transaction until its save); `joined`; `none` for a command that failed before either was known |
| `exception` | the class's simple name, or `none` |
| `store.name` | `StoreOptions.storeName` |

The span also has `flush.operations` and `flush.round_trips`; they are high-cardinality, so they reach no meter.
`StoreCommandContext` is public: an application's `GlobalObservationConvention<StoreCommandContext>` replaces the name
and the tags, and its handlers and filters can read it.

**`marten.event.append`** has Marten's two tags on every count: the event's type name, and the event's own tenant, which
in a save of several tenants is not always the session's. With no tenant named it is Marten's `*DEFAULT*`. **The tag adds
a time series for each tenant and event type.** An application with many tenants drops it on its registry, and the counts
add up under the event type alone:

```java
registry.config().meterFilter(new MeterFilter() {
    @Override public Meter.Id map(Meter.Id id) {
        if (!id.getName().equals(EventAppendMetrics.EVENT_APPEND)) return id;
        return id.replaceTags(id.getTags().stream().filter(tag -> !tag.getKey().equals("tenant.id")).toList());
    }
});
```

**Nothing else names a tenant, and no stream id, document id or body is ever a tag, a span attribute or an error text.**
That is why the span's error is a stand-in
(`StoreCommandFailure`): a tracing handler writes an error's message onto the span, and the store's and
PostgreSQL's messages name ids (`Key (id)=(…) already exists`). The stand-in's message is the exception's class, the
outcome and the SQLSTATE, with the original stack frames. The caller gets the exception itself.

**Joined transactions.** A save or a command in a transaction somebody else ends (mode C, a caller's connection) ends
its observation when it returns, with the outcome `handed_over`, whether or not it wrote anything. What becomes of that
transaction is not recorded: the commit may come much later, or never.

**The store's own saves.** The tombstones of a failed save are written by a save of the store's own, in the background:
it is a `unit_of_work` observation too, with no parent.

**`marten.fetch_for_writing.events_replayed`** is Marten's histogram with Marten's two tags: `aggregate.type`, the
class's canonical name (Marten's `FullNameInCode`), and `fetch.plan`. `Live` records every event of the stream on
every fetch, or the ones after the cached version for a type that opted in to the aggregate write cache; `Inline`
records 0, because the snapshot is at the stream's version. Marten's `Async` comes with the
daemon. Every stream counts for itself, in
`fetchManyForWriting` and in a batch too. A fetch refused for the version it expected records nothing, as in Marten (read from its source).

**The observation opens no scope.** It is a child of the caller's current span and nothing becomes its child, so a
session opened inside a command starts with the caller's ids, as one opened outside does.

## Trace context onto events

A session starts with the current trace's id as its correlation id, and with the W3C `traceparent` of the current
span's **parent** as its causation id: `00-<trace id>-<parent span id>-<flags>`, the form Marten 10.7.0 stores
(`Activity.ParentId`). The events keep both where the store has the columns. A value set on the session wins; with no
current span both are null; a root span has no parent, so no causation id. The four facts of JasperFx's
`ActivityCorrelationCompliance` run in this module's tests.

Measured (`TraceContextCorrelationSourceTests`, Micrometer Tracing 1.8.1 on its OpenTelemetry and Brave bridges with
their real SDKs; the .NET side on .NET 10):

- `TraceContext.parentId()` is the parent span id on both bridges. Under a parent in another process, the causation id
  is the text of the `traceparent` header it sent.
- **The flags are the current span's, where .NET's are the parent's**, which Micrometer Tracing does not say: `01` when
  sampled, `00` when not. The two are equal wherever the sampler follows the parent's decision. They differ under a
  sampler that decides for each span by itself.
- **An unsampled span has no parent id on the OpenTelemetry bridge**, and has one on Brave. The trace id is there on
  both. With OpenTelemetry and a sampling probability below 1 (Spring Boot's default is 0.1), the events of unsampled
  traces have a correlation id and no causation id. .NET's `Activity` keeps its parent either way.
- Brave can be set to 64-bit trace ids. The correlation id is then those 16 digits, and the causation id holds them
  padded to 32, as the W3C form asks.

## What it costs a save

Measured with `./gradlew :critterstack-micrometer:jmh` (JMH, `-prof gc`, one thread, JDK 25, PostgreSQL latest in a
container on the same 4-core Linux machine). *Nobody listens* is all three types on the store, over an observation
registry with no handler, a composite meter registry with no registry in it and the no-op tracer: what an application
has that depends on the module and exports nothing. *Meters* is Micrometer's meter handler over a `SimpleMeterRegistry`.

| | without the module | nobody listens | meters |
|---|---|---|---|
| the observer's callbacks of one save | 0.6 ns, 0 B | 15 ns, 0 B | 1,308 ns, 2,304 B |
| a session that starts a stream of two events, and its save | 533 ± 149 µs, 8,185 ± 55 B | 539 ± 111 µs, 8,264 ± 46 B | 481 ± 28 µs, 10,887 ± 44 B |

With nobody listening the observer allocates nothing, and a whole save's time and allocation are within the run's error
of a store without the module. The times of a save are a commit's and differ by less than their error, so read the
allocation.

## What is not here

- The daemon's meters (`marten.daemon.*`, `marten.<projection>.*`) and its spans: there is no daemon yet.
- A metric for a bulk insert: the observer hears only its SQL.

# Internal lookups: what replaces `ImHashMap` on the JVM

Issue [#27](https://github.com/JasperFx/CritterStackOnTheJVM/issues/27). The owner's direction (2026-12-22): "use the
fastest, immutable collections possible for the internals wherever the Marten and JasperFx version uses ImHashMap".

On .NET, Marten, JasperFx and Weasel hold an `ImHashMap<TKey, TValue>` in a field and replace the field with a new map
on each write (`_map = _map.AddOrUpdate(key, value)`): about 74 uses in Marten and about 60 in JasperFx and
JasperFx.Events by the issue's count, and a few in Weasel. Nearly every one is keyed by a type or a string, read on
every operation, and written only when a type, a tenant or a database is first seen. This page says what the JVM code uses in those places, and the measurements behind the choice.

## The rule

| The lookup | Use |
|---|---|
| Keyed by `Class`, owned by an instance (a store, a database, a registry), read on every operation, written rarely | `net.jasperfx.internal.ClassLookup<V>` |
| Keyed by `Class`, process-wide (a static field), the value derived from the class alone | `java.lang.ClassValue<V>` in a `static final` field |
| Keyed by a `String` or another value with `equals` and `hashCode` (an alias, a tenant id, a database name, an `Identifier`), read on every operation, written rarely | `net.jasperfx.internal.KeyLookup<K, V>` |
| Written on most operations; or keyed by stored data, with no bound on how many keys arrive; or holding a value that must be built exactly once because building it has an effect (a connection pool, a database that is later closed) | `java.util.concurrent.ConcurrentHashMap` |

- `ClassLookup` and `KeyLookup` are one immutable open-addressing table each (keys and values interleaved in one
  array, linear probing), held in a volatile field. A read is one volatile load and a probe, with no lock and no
  allocation. A write copies the table and swaps the reference with a compare-and-set, so no write is lost when two
  writers race. (.NET's plain field assignment can lose one where no lock guards it.)
- Their `computeIfAbsent` may run its function on more than one racing thread; the first value stored wins and every
  caller gets it. That is why a value with an effect belongs in a `ConcurrentHashMap`, whose `computeIfAbsent` and
  `compute` run the function once.
- A write costs time and memory in proportion to the table (the write table below). At a few hundred entries that is
  microseconds, paid once per key. It is the wrong structure for a map that changes on every operation.
- `ClassValue` is for a static cache because its value lives and dies with its class. A static map keyed by `Class`
  keeps every key's class loader alive. Do not use a `ClassValue` per instance: a value that refers back to its owner
  keeps the owner alive through the class.
- Both lookups live in `jasperfx`, which stays pure Java with no dependencies; `weasel` and `marten` use them from
  there. They are public only because Java has no other way to share a class between modules. They are not an API.

## What was measured

`spikes/src/jmh/kotlin/net/jasperfx/spikes/LookupBenchmark.kt`, three JMH benchmarks:

| Benchmark | Measures |
|---|---|
| `ClassKeyLookupBenchmark` | a lookup by `Class`, at 16, 64 and 256 entries. The keys are real classes of `java.base`, so their identity hashes are real |
| `StringKeyLookupBenchmark` | a lookup by `String`, at 16, 64 and 256 entries. The keys are alias-shaped (`customer_account_status_changed_v3`, 12 to 35 characters). Every probe is an equal string but a different instance, as a string just read from a `type` column is, so `equals` compares the characters |
| `LookupWriteBenchmark` | adding one entry and taking it out again, at 16 and 256 entries: the price of a write |

- Every lookup hits. In the store a miss happens once per key, and then the key is registered.
- One invocation looks up a fixed pseudo-random sequence of 1,024 keys, and the score is divided by 1,024: nanoseconds
  per lookup, back to back.
- The copy-on-write candidates are read through a volatile field on every lookup, as the store would hold them.
- Allocation is `gc.alloc.rate.norm` from `-prof gc`, in bytes per lookup (per add-and-remove in the write table).
- Each number is JMH's mean over 2 forks of 3 measured one-second iterations after 2 warm-up iterations (3 forks in
  run 3). Where a candidate was measured in more than one run, the cell is the lowest and highest of those means.

```bash
./gradlew :spikes:jmh -Pjmh.includes=Lookup -Pjmh.resultsFile=build/lookup.json
python3 tools/lookup_benchmark_table.py spikes/build/lookup.json
```

Machine: Apple M5 Max (18 cores), macOS 26.4.1, OpenJDK 25.0.5.1 (64-Bit Server VM, G1, `-Xms2g -Xmx2g`), JMH 1.37,
on 2026-12-22. Every run held the machine lock, so nothing else heavy was running.

| Run | What ran | Time |
|---|---|---|
| 1 | `ClassKeyLookupBenchmark` with one lookup per invocation. **Discarded**: the harness's own floor was 1.6 to 1.9 ns and the candidates measured 1.4 to 2.4 ns, one of them below the floor. The benchmark then moved to 1,024 lookups per invocation | 5 min |
| 2 | All three benchmarks, every candidate | 11 min |
| 3 | The candidates within half a nanosecond of each other, 3 forks | 7 min |
| A/B | `ClassLookup` and `KeyLookup` at most half full and at most a quarter full (lookup and write), with `HashMap` by string as a control: half, quarter, half, quarter, one after another | 9 min |

`ClassLookup` and `KeyLookup` were at most half full in runs 2 and 3. The numbers in the tables below are for the tables
as delivered, at most a quarter full, from the two quarter-full passes of the A/B.

## Results

### Lookup by `Class` (ns per lookup)

| Candidate | 16 entries | 64 entries | 256 entries | B/op | Runs |
|---|---:|---:|---:|---:|---|
| **`ClassLookup`** (delivered) | 1.44 | 1.15 | 1.10 to 1.11 | 0 | A/B |
| `HashMap`, copied on write | 1.21 to 1.22 | 1.18 to 1.19 | 1.14 to 1.17 | 0 | 2, 3 |
| `IdentityHashMap`, copied on write | 1.11 to 1.15 | 1.20 to 1.22 | 1.28 to 1.34 | 0 | 2, 3 |
| `ClassValue` in a static final field | 1.20 to 1.37 | 1.20 to 1.38 | 1.40 to 1.66 | 0 | 2, 3 |
| `ClassValue` in an instance field | 1.52 | 1.43 | 1.85 | 0 | 2 |
| `ConcurrentHashMap` | 1.64 to 1.66 | 1.59 to 1.64 | 1.54 to 1.56 | 0 | 2, 3 |
| `Map.copyOf` (JDK immutable map) | 1.55 | 1.72 | 1.74 | 0 | 2 |
| kotlinx `PersistentHashMap` (hash trie) | 2.23 | 2.49 | 3.47 | 0 | 2 |
| Capsule `PersistentTrieMap` (CHAMP trie) | 3.52 | 8.33 | 7.74 | 5 to 16 | 2 |
| the key sequence alone | 0.08 | 0.08 | 0.09 | 0 | 2 |

### Lookup by `String` (ns per lookup)

| Candidate | 16 entries | 64 entries | 256 entries | B/op | Runs |
|---|---:|---:|---:|---:|---|
| **`KeyLookup`** (delivered) | 2.29 to 2.35 | 2.40 to 2.41 | 2.63 to 2.64 | 0 | A/B |
| `HashMap`, copied on write | 2.48 to 3.03 | 2.67 to 3.17 | 2.69 to 3.20 | 0 | 2, 3, A/B |
| `ConcurrentHashMap` | 2.60 to 2.87 | 2.76 to 3.17 | 2.83 to 3.37 | 0 | 2, 3 |
| `Map.copyOf` (JDK immutable map) | 2.71 | 4.46 | 5.24 | 0 | 2 |
| kotlinx `PersistentHashMap` (hash trie) | 2.65 | 4.44 | 5.31 | 0 | 2 |
| Capsule `PersistentTrieMap` (CHAMP trie) | 3.84 | 8.91 | 9.94 | 2 to 16 | 2 |
| the key sequence alone | 0.07 | 0.07 | 0.07 | 0 | 2 |

### Add one entry and take it out again (ns per pair; bytes allocated per pair, at 16 and at 256 entries)

| Candidate | 16 entries | 256 entries | B per pair | Runs |
|---|---:|---:|---:|---|
| `ConcurrentHashMap` | 15 | 12 | 32 | 2 |
| kotlinx `PersistentHashMap` (hash trie) | 41 | 66 | 512 to 776 | 2 |
| Capsule `PersistentTrieMap` (CHAMP trie) | 52 | 73 | 520 to 784 | 2 |
| **`ClassLookup`** (delivered) | 137 to 140 | 2,236 to 2,262 | 2,080 to 32,800 | A/B |
| **`KeyLookup`** (delivered) | 123 to 128 | 2,349 to 2,590 | 2,080 to 32,800 | A/B |
| `HashMap`, copied on write | 203 | 2,428 | 1,504 to 20,704 | 2 |
| `Map.copyOf` (JDK immutable map) | 432 | 6,188 | 2,592 to 35,232 | 2 |

The copy-on-write candidates copy the whole table twice here; the tries copy two paths; `ConcurrentHashMap` updates in
place.

### Half full or a quarter full

| Benchmark | Entries | Half full, two passes | Quarter full, two passes |
|---|---:|---:|---:|
| `ClassLookup`, lookup | 16 | 1.09, 1.09 | 1.44, 1.44 |
| `ClassLookup`, lookup | 64 | 1.20, 1.18 | 1.15, 1.15 |
| `ClassLookup`, lookup | 256 | 1.25, 1.25 | 1.10, 1.11 |
| `KeyLookup`, lookup | 16 | 2.35, 2.29 | 2.29, 2.35 |
| `KeyLookup`, lookup | 64 | 2.77, 2.73 | 2.40, 2.41 |
| `KeyLookup`, lookup | 256 | 3.11, 3.10 | 2.64, 2.63 |
| `HashMap` by string, lookup (control: no setting applies) | 16 | 2.48, 2.50 | 2.54, 2.51 |
| `HashMap` by string, lookup (control: no setting applies) | 64 | 2.67, 2.68 | 2.71, 2.72 |
| `HashMap` by string, lookup (control: no setting applies) | 256 | 2.69, 2.70 | 2.71, 2.79 |
| `ClassLookup`, add and remove | 16 | 96, 94 (1,056 B) | 137, 140 (2,080 B) |
| `ClassLookup`, add and remove | 256 | 1,488, 1,486 (16,416 B) | 2,236, 2,262 (32,800 B) |
| `KeyLookup`, add and remove | 16 | 102, 101 (1,056 B) | 123, 128 (2,080 B) |
| `KeyLookup`, add and remove | 256 | 1,674, 1,668 (16,416 B) | 2,590, 2,349 (32,800 B) |

The two passes of each setting agree to within 0.06 ns on every lookup. The rule was fixed before the run: a quarter
full wins only if the sum of its six lookup means is lower by more than 0.15 ns. It was 11.05 ns against 11.71 ns.

## What the numbers say

1. **The persistent hash tries lose on reads**, which is what these lookups do. kotlinx's `PersistentHashMap` costs
   2.2 to 3.5 ns by class and 2.7 to 5.3 ns by string, growing with the size. Capsule's `PersistentTrieMap` costs
   3.5 to 9.9 ns and allocates on a lookup (up to 16 B). They win on writes by 30 times at 256 entries (66 to 73 ns
   against 2.2 to 2.6 µs), which these lookups almost never do.
2. **`Map.copyOf` is not the fast immutable map.** By string it costs 4.5 ns at 64 entries and 5.2 ns at 256, about
   twice `KeyLookup`, and it is the most expensive of all to rebuild (6.2 µs and 35 KB at 256 entries).
3. **By class**, `ClassLookup`, a copy-on-write `HashMap`, a copy-on-write `IdentityHashMap` and a static-final
   `ClassValue` are within 0.6 ns of each other. `ClassLookup` is the fastest at 256 entries (1.11 ns against 1.14 to
   1.66), level with the best at 64 (1.15 against 1.18 to 1.38), and the slowest of the four at 16 (1.44 against 1.11
   to 1.37). `ConcurrentHashMap` costs 1.54 to 1.66 ns: `ClassLookup` saves 0.2 ns at 16 entries and 0.45 ns at 64
   and 256.
4. **By string**, `KeyLookup` (2.3, 2.4 and 2.6 ns) is faster than a copy-on-write `HashMap` measured in the same
   passes (2.5, 2.7 and 2.7 ns). `ConcurrentHashMap` measured 2.6 to 3.4 ns in runs 2 and 3, where `HashMap` moved
   between 2.5 and 3.2 ns from one run to the next. So against `ConcurrentHashMap` the saving by string is a few tenths
   of a nanosecond at most *(inferred: the two were not measured in the same pass)*.
5. **No lookup allocates**, except Capsule's.
6. **A quarter full beats half full** at 64 and 256 entries for both key kinds (by 0.04 to 0.14 ns by class, 0.34 to
   0.47 ns by string), ties by string at 16, and loses by class at 16 (1.44 against 1.09 ns, in both passes). The cause
   of that one loss was not found. A quarter-full table costs twice the memory (8 KB for 256 entries with compressed
   references, 33 KB allocated per add-and-remove pair) and 25 to 50% more time per write.
7. **A write to either lookup costs 0.13 µs at 16 entries and 2.2 to 2.6 µs at 256**: about 9 times a
   `ConcurrentHashMap` update at 16 entries and about 200 times at 256. That is why the rule has its fourth row.

What was not measured: lookups that miss, a cold cache, more than one reading thread *(inferred: reads take no lock
in any candidate, so they should scale alike)*, and JDK versions other than 25.

So the choice is one table of our own per key kind. Among the immutable candidates it is the fastest to read by string
at every size; by class it is the fastest at 256 entries, level with the best at 64 and behind at 16. Among the copy-on-write tables it is also the cheapest to copy at 16
entries and level with a `HashMap` at 256. The tries are far cheaper to write and slower to read, and these lookups
read. The gain over `ConcurrentHashMap` is small: 0.2 to 0.45 ns per lookup by class, and a few tenths of a nanosecond
at most by string. The lookups have two advantages besides speed: a reader always sees one consistent snapshot, and a
change touching two keys (`EventRegistry.mapEventType` moving a mapping from one alias to another) is one swap.

## The pass over the main sources

The library modules' main sources had 12 `ConcurrentHashMap` fields (18 lines naming the type; issue #27 counted 25
uses). Nine moved, because they are keyed by a type or a string, read on every operation, and written rarely:

| Field | Was | Now | .NET |
|---|---|---|---|
| `EventRegistry.eventTypes` (`jasperfx`) | `ConcurrentHashMap<Class, EventMapping>` | `ClassLookup` | `ImHashMap<Type, IEventType>` |
| `EventRegistry.eventTypesByAlias` | `ConcurrentHashMap<String, EventMapping>` | `KeyLookup`; `mapEventType` moves a mapping to its new alias in one swap (`rekey`) where it was a remove and a put | |
| `EventRegistry.aliasByAggregateType` | `ConcurrentHashMap<Class, String>` | `ClassLookup` | |
| `EventRegistry.aggregateTypeByAlias` | `ConcurrentHashMap<String, Class>` | `KeyLookup` | |
| `EventRegistry.eventTypeByJavaName` | `ConcurrentHashMap<String, Class>` | `KeyLookup` | |
| `Evolvers.CACHE` (`jasperfx`, static) | `ConcurrentHashMap<Class, Evolver>` | `ClassValue`: process-wide and derived from the class alone | `EventIdentity`'s static `ImHashMap<Type, object>` is the same shape, and was already a `ClassValue` here |
| `DatabaseBase.checks` (`weasel`) | `ConcurrentHashMap<Class, Boolean>` | `ClassLookup`: asked on every operation (`ensureStorageExists`), written once per feature, emptied as a whole | `ConcurrentDictionary<Type, bool>` in Weasel. Moved all the same: it fits the pattern exactly |
| `SingleServerDatabaseCollection.databases` (`weasel`) | `ConcurrentHashMap<String, T>` | `KeyLookup`: read on every tenant resolution, written under the collection's lock | `ImHashMap<string, T>` |
| `UpsertDocument.SQL_CACHE` (`marten`, static) | `ConcurrentHashMap<Identifier, String>` | `KeyLookup<Identifier, String>`: read by every upsert, written once per table | |

Three stayed, each with a comment in the source saying why, and one structure that is not a map at all:

| Field | Why it stays a concurrent mutable map |
|---|---|
| `EventRegistry.missedJavaNames` (`jasperfx`) | A negative cache. Its keys are class names read from stored rows, so there is no bound on how many arrive, and it is written on every miss. It is read only after `eventTypeByJavaName` has already missed |
| `DefaultDataSourceFactory.dataSources` (`weasel`) | `computeIfAbsent` builds each connection pool exactly once. A swapped immutable map can build a value twice when two threads race, and a second pool would have to be found and closed. Nothing reads it per operation |
| `MasterTableTenancyBase.databases` (`weasel`) | `compute` builds, replaces and evicts a tenant's database atomically per key, so each database is built once and closed once. Weasel uses a `ConcurrentDictionary` here too |
| `CompositeCache` (`weasel`) | Not a `ConcurrentHashMap`: a bounded, lock-free intern table keyed by the builder's shape hash and compared against a `StringBuilder`, built for that one job in spike 1 |

`weasel` now depends on `jasperfx` (an `implementation` dependency, for `net.jasperfx.internal` only), as Weasel.Core
references JasperFx on .NET. `jasperfx` has no dependencies, so nothing else comes with it.

## The benchmark's dependencies

kotlinx.collections.immutable 0.5.2 and Capsule 0.7.2 are on the `jmh` configuration of `spikes` only. Capsule is not
on Maven Central; `spikes/build.gradle.kts` adds its authors' repository (`releases.usethesource.io`) for the
`io.usethesource` group and nothing else. No library module depends on either.

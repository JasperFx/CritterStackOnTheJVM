# Wolverine's transactional outbox and inbox on Marten/PostgreSQL: how it works

A read-only map, written to be compared mechanism by mechanism with namastack-outbox and Spring Modulith's event
publication registry for a Kotlin/JVM port of Marten.

## Which code this describes

- **Wolverine:** `wolverine` at `8950931d1` (branch `wolverine-7-3`, 2026-12-19).
  - This is the clean checkout nearest the latest release, V7.2.0 (`cd50f1345`, 2026-12-16): only 21 commits past the tag.
  - The only persistence-adjacent files that changed since the tag are codegen frame providers (`git diff --stat V7.2.0..HEAD`). For everything below, this checkout is effectively V7.2.0.
  - `origin/main` is `91802aed0`, 155 commits past V7.2.0. `wolverine (a 7.3 integration branch)` (`9df0866c4`) is `origin/main` plus 31 unreleased commits.
  - The durability changes in that unreleased line are listed under "Pending changes after 7.2" at the end.
  - The primary `wolverine` checkout has 92 dirty files on a docs branch, so I did not use it.
- **Marten:** `marten` at `7421cba17` (local master).
  - `origin/master` is `ffcca7669`, which is 10.5.0.
  - The `marten` path named in the brief does not exist.
- **Path abbreviations used below:**
  - `W/` = `wolverine/src/Wolverine/`
  - `RDBMS/` = `wolverine/src/Persistence/Wolverine.RDBMS/`
  - `PG/` = `wolverine/src/Persistence/Wolverine.Postgresql/`
  - `WM/` = `wolverine/src/Persistence/Wolverine.Marten/`
  - `M/` = `marten/src/Marten/`

---

## 1. What is stored

### Outgoing table: `wolverine_outgoing_envelopes` (`PG/Schema/OutgoingEnvelopeTable.cs`)

| column | type | notes |
|---|---|---|
| `id` | uuid PK | `:22`. The envelope id is a sequential Guid (`W/Envelope.cs:527`, `EnvelopeIds.NextSequentialGuid`) |
| `owner_id` | int NOT NULL | `:23`. The node number of the owning node. `0` = any node, i.e. recoverable (`TransportConstants.AnyNode`) |
| `destination` | varchar NOT NULL | `:24`. The destination URI string. Recovery is keyed on it |
| `deliver_by` | timestamptz | `:25`. Expiry. Expired rows are discarded at recovery |
| `body` | bytea NOT NULL | `:26`. The whole serialized envelope (see "How an envelope is serialized" below), not just the message |
| `attempts` | int default 0 | `:28` |
| `message_type` | varchar NOT NULL | `:30` |
| `timestamp` | timestamptz default `clock_timestamp()` | `:34-37`. Provisioned since 7.0. Used only by the `OutboxStaleTime` sweep. `clock_timestamp()` rather than `now()` because of GH-5056 (`:10-17`) |

Indexes, all partial:

- `idx_..._stale (timestamp) where owner_id = 0` (`:43-47`)
- `idx_..._owner (owner_id) where owner_id <> 0`, for the dead-owner sweep (`:57-61`)
- `idx_..._recover (destination) where owner_id = 0`, for the recovery poll (`:67-71`)

There is **no ordering column**: no sequence, and recovery reads with no `ORDER BY` (`PG/PostgresqlMessageStore.cs:713-717`).

### Incoming table: `wolverine_incoming_envelopes` (`PG/Schema/IncomingEnvelopeTable.cs`)

Columns:

- `id` uuid PK (`:14`).
- `status` varchar NOT NULL (`:15`): `Incoming`, `Scheduled` or `Handled`.
- `owner_id` int NOT NULL (`:16`).
- `execution_time` timestamptz (`:17`): when a scheduled row is due.
- `attempts` (`:18`).
- `body` bytea (`:19`).
- `message_type` (`:21`).
- `received_at` varchar (`:23-30`): the listener URI the envelope arrived at.
  - It is part of the PK only under `MessageIdentity.IdAndDestination`. The default is `IdOnly` (`W/DurabilitySettings.cs:178`).
- `keep_until` timestamptz (`:33`): the retention of a Handled row.
- `group_id` varchar (`:38`, GH-5167): written for scheduled message management.
- `timestamp` default `now()` (`:42-45`): used by the `InboxStaleTime` sweep.

Optional `EnableInboxPartitioning`, off by default (`W/DurabilitySettings.cs:592`):

- The table becomes `PARTITION BY LIST(status)` with partitions `incoming`, `scheduled` and `handled`.
- `status` joins the PK (`:47-54`).

Partial indexes:

- `_owner (owner_id) where owner_id <> 0` (`:64-68`)
- `_recover (received_at) where status='Incoming' and owner_id=0` (`:76-80`)
- `_keep_until (keep_until) where status='Handled'` (`:86-90`)
- `_scheduled (execution_time) where status='Scheduled'` (`:99-103`)
- `_group_id (group_id) where status='Scheduled'` (`:106-110`)

**Durable local queues live in this same table.** A message published to `local://...` with durable mode is written as an *incoming* row, not an outgoing one (`W/Persistence/Durability/IEnvelopeTransaction.cs:43-57`).

**Scheduled messages also live here**, as `status='Scheduled'` rows (§8).

### Dead letter table: `wolverine_dead_letters` (`PG/Schema/DeadLettersTable.cs`)

- Base columns: `id` PK, `execution_time`, `body` bytea, `message_type`, `received_at` (PK under `IdAndDestination`), `source`, `exception_type`, `exception_message`, `sent_at`, `replayable` bool (`:12-33`).
- Partial index `replayable = true` (`:40-44`).
- GH-5209 columns: `failure_group`, `failure_title`, `failed_at`, `first_failed_at`, `replay_count`, `last_replayed_at`, `archived_at` (`:47-53`).
- Also `saga_id` (`:61`) and `tag` (`:68`).
- `expires` and its index when DLQ expiration is on (`:74-85`).
- Companion table `wolverine_dead_letter_history`, for replay history (`RDBMS/DatabaseConstants.cs:32`).

### Node and ownership tables (main store only)

These are built in `PG/PostgresqlMessageStore.cs:1236-1313`.

- `wolverine_nodes`: `id` uuid PK, **`node_number SERIAL`**, `description`, `uri`, `started`, `health_check` default `now()`, `version`, `capabilities text[]`, `load_factor` (`:1238-1256`).
  - Registration is `insert ... returning node_number` (`PG/PostgresqlNodePersistence.cs:63-78`).
  - So **each process start gets a fresh node number**.
  - That number is what goes in every `owner_id`: `Durability.AssignedNodeNumber`, or 0 under ServerlessWithOutbox (`W/DurabilitySettings.cs:390-392`).
- `wolverine_node_assignments`: agent URI PK, plus `node_id` FK with cascade delete (`:1258-1264`).
- `wolverine_node_records`, an event log (`:1288-1294`).
- `wolverine_agent_restrictions` (`:1296-1302`).
- `wolverine_control_queue` (`:1266-1277`).
- `wolverine_tenants` (`:1279-1286`).

### Other tables in the same schema, each opt-in

- `wolverine_deduplication`: `deduplication_id varchar(250)` PK, `expires`, `envelope_id` (`PG/Schema/DeduplicationTable.cs:28-34`).
- `wolverine_deduplication_hashed`: PK is `bytea` SHA-256 (`PG/Schema/HashedDeduplicationTable.cs:36-49`).
- `wolverine_deduplicated_responses`, `wolverine_recurring_messages`, `wolverine_native_scheduled` and `wolverine_saga_history` (`PG/PostgresqlMessageStore.cs:1185-1223`).

### How an envelope is serialized

`W/Runtime/Serialization/EnvelopeSerializer.cs:460-566` writes a custom binary format with `BinaryWriter`:

1. `SentAt` as an int64.
2. A header count: a placeholder, back-patched after the headers are written (`:464-474`).
3. Key/value string pairs for every non-null typed property (`:488-537`):
   - source, message-type, reply-uri, content-type, correlation-id, conversation-id, destination, saga-id, parent-id, tenant-id, topic, user
   - accepted content types, id, reply-requested, ack-requested, is-response
   - **group-id, deduplication-id, partition-key**
   - scheduled time and keep-until, as ISO strings
   - attempts, deliver-by
4. Then the loose `Headers`, skipping reserved keys (GH-3408, `:544-563`).
5. Finally an int32 length and the **already-serialized message body bytes** (`:476-481`). That body is JSON by default, produced by the endpoint's serializer.

So the `body` column holds the envelope header block plus the message body, in one bytea.

The columns `owner_id`, `destination`, `status` and so on are **denormalized copies**, kept for querying. Recovery deserializes `body` to rebuild the full envelope.

Batched messages are a count followed by the singles (`:420-434`).

---

## 2. Writing outgoing messages in the Marten transaction

### The contract

`IEnvelopeTransaction` (`W/Persistence/Durability/IEnvelopeTransaction.cs:7-17`) has these members:

- `PersistOutgoingAsync(Envelope)` and `PersistOutgoingAsync(Envelope[])`
- `PersistIncomingAsync(Envelope)`
- `RollbackAsync()`
- `TryMakeEagerIdempotencyCheckAsync(...)`

The extension `PersistAsync(transaction, envelope)` routes each envelope (`:41-71`):

- A `local://` destination goes to `PersistIncomingAsync`, after `DurableLocalQueue.PrepareForInbox` and `ChooseInboxOwner`.
- Otherwise, `Status=Outgoing` goes to `PersistOutgoingAsync`.
- `Incoming`, `Scheduled` or `Handled` go to `PersistIncomingAsync`.

### The flow, from publish to commit

1. **The session is opened and enlisted.** For a handler or HTTP endpoint, the generated code asks `OutboxedSessionFactory.OpenSession(MessageContext)` (`WM/Publishing/OutboxedSessionFactory.cs:161-222`) for the session. That method:
   - overrides the context's store;
   - stamps causation, correlation and last-modified-by on the session;
   - **`new MartenEnvelopeTransaction(session, context)` and `context.EnlistInOutbox(transaction)`** (`:199-200`). `EnlistInOutbox` just sets `MessageBus.Transaction` (`W/Runtime/MessageBus.cs:399-402`). `EnlistInOutboxAsync` also copies already-outstanding envelopes over (`:404-415`, `MessageContext.CopyToAsync` at `W/Runtime/MessageContext.cs:1352`).
   - adds the Marten `IDocumentSessionListener` `FlushOutgoingMessagesOnCommit(context, store, flushAsPipeline: true)` (`:221`);
   - optionally adds `PublishIncomingEventsBeforeCommit` (`:202-205`).
2. **Publishing.** `PublishAsync`/`SendAsync` route the message and call `PersistOrSendAsync` (`W/Runtime/MessageBus.cs:472-556`). When `Transaction != null`:
   - Only durable envelopes are kept (`:497-517`).
   - Envelopes whose sender is latched (circuit open) get `OwnerId = 0` (`:519-525`).
   - Then `Transaction.PersistAsync(envelopes)` runs (`:527`).
   - The envelopes are added, de-duplicated, to the in-memory `_outstanding` list (`:545`; see the warning at `:533-544`).
   - Without a transaction it is store-and-forward immediately (`:554`).
3. **Queueing into Marten.** `MartenEnvelopeTransaction.PersistOutgoingAsync` calls `Session.StoreOutgoing(Store, envelope, _nodeId)` (`WM/MartenEnvelopeTransaction.cs:38-49`).
   - That is `session.QueueOperation(new StoreOutgoingEnvelope(...))` (`WM/Persistence/Operations/MartenStorageExtensions.cs:14-19`).
   - **This is a Marten `IStorageOperation`.** Nothing touches the database at publish time.
4. **The INSERT itself.** `StoreOutgoingEnvelope.ConfigureCommand` writes one statement into the session's batch (`WM/Persistence/Operations/StoreOutgoingEnvelope.cs:27-46`):
   - `insert into <schema>.wolverine_outgoing_envelopes (body, id, owner_id, destination, deliver_by, attempts, message_type) values (...)`
   - `body` is `EnvelopeSerializer.Serialize(Envelope)`, which is serialized at commit time.
   - It reports `DocumentType => typeof(Envelope)` (`:63`). That is why `Envelope` is registered as a single-tenanted, unpartitioned Marten document (`WM/MartenIntegration.cs:338-340`): Marten checks storage for every queued operation's document type.
   - Durable local-queue publishes queue `StoreIncomingEnvelope` the same way (`WM/Persistence/Operations/StoreIncomingEnvelope.cs:25-49`).
5. **Cascading messages are queued before the commit.** The handler's return-value frames, which enqueue the cascading messages, are placed **before** the postprocessors, which include `DocumentSessionSaveChanges` and `FlushOutgoingMessages` (`W/Runtime/Handlers/HandlerChain.cs:816-829`; the comment at `:816-817` says why). The Marten transactional policy adds those postprocessors (`WM/Persistence/Sagas/MartenPersistenceFrameProvider.cs:223-240`).
6. **Commit.** `SaveChangesAsync` runs the steps in this order (`M/Internal/Sessions/DocumentSessionBase.SaveChanges.cs`):
   1. `listener.BeforeSaveChangesAsync`, for every listener (`:74-77`). Here `FlushOutgoingMessagesOnCommit` queues two more operations:
      - the inbox mark-as-handled, as one or two `QueuedEnvelopeSql` statements (`WM/FlushOutgoingMessagesOnCommit.cs:26-46`);
      - the `AssertNotHandledElsewhere` fence (`:50-54`).
   2. `new UpdateBatch(_workTracker.AllOperations)` (`:86`), then `ExecuteBatchAsync` (`:90`).
      - Pages are split at `UpdateBatchSize`, default 500 operations (`M/Internal/UpdateBatch.cs:48-72`, `M/StoreOptions.cs:900`).
      - Each page is one `NpgsqlBatch`, executed inside one `BEGIN`/`COMMIT` on one connection (`M/Internal/Sessions/AutoClosingLifetime.cs:146-241`).
      - Marten `ITransactionParticipant`s run `BeforeCommitAsync` just before `COMMIT` (`:222-228`) and `AfterCommitAsync` after it (`:236-242`).
   3. `listener.AfterCommitAsync` (`:120-123`).

**Answer:** it is a **storage operation queued into Marten's unit of work** (`IStorageOperation`), with an `IDocumentSessionListener` for the before-save and after-commit hooks. It is *not* an `ITransactionParticipant`. **The outbox INSERT rides the same `NpgsqlBatch` as the documents and events.** That means zero extra round trips at commit, unless the operation count crosses a page boundary of 500.

### Projection side effects

Async daemon side effects (`RaiseSideEffects`/`PublishMessage`) take a parallel path through `StoreOptions.Events.MessageOutbox = new MartenToWolverineOutbox(...)` (`WM/MartenIntegration.cs:292`):

- `CreateBatch` builds a `MessageContext` enlisted in a `MartenEnvelopeTransaction` on the daemon's own session (`WM/Publishing/MartenToWolverineOutbox.cs:23-27`).
- So side-effect messages land in the projection batch's transaction.
- `MartenToWolverineMessageBatch.AfterCommitAsync` flushes them (`WM/Publishing/MartenToWolverineMessageBatch.cs:42-45`).

### Without Marten

`MessageContext` is its own `IEnvelopeTransaction` (`W/Runtime/MessageContext.cs:1262-1293`). It only collects envelopes, and each is written at flush by store-and-forward on its own connection:

- `DurableSendingAgent.storeOutgoingAsync` stores first, then posts to the send block (`W/Persistence/Durability/DurableSendingAgent.cs:351-371, 444-459`).
- This is *not* atomic with any business write.
- `PersistOutgoingMessagesBeforeCompletion` batches these writes before completion (`MessageContext.cs:750-816`).

---

## 3. What happens right after commit

### The relay is in-process and immediate

`FlushOutgoingMessagesOnCommit.AfterCommitAsync` calls `DocumentSessionOutboxCommit.AfterCommitAsync()` (`WM/FlushOutgoingMessagesOnCommit.cs:59-62`, `RDBMS/Outbox/DocumentSessionOutboxCommit.cs:105-117`). That method:

1. Flips the in-memory envelope to `Handled`, and only now: flipping before the commit is what broke Bug_discard_after_failed_outbox_commit (`:20-24`).
2. Calls `context.FlushOutgoingMessagesFromPipelineAsync()`.

`MessageContext.flushOutgoingMessagesAsync` (`W/Runtime/MessageContext.cs:293-301`) then:

1. Snapshots `_outstanding` under a lock (`beginFlushAsync`, `:589-663`).
2. `flushEnvelopesAsync` sends each envelope in order. It falls back to per-destination lanes only when one destination blocks (GH-5587, `:309-376`).
3. `flushEnvelopeAsync` (`:665-740`):
   - **Not scheduled:** `envelope.QuickSendAsync()` (`:728-739`), then `Sender.EnqueueOutgoingAsync` (`W/Envelope.Internals.cs:559-608`), which is no second store because the row already exists. That posts to the sending agent's `RetryBlock<Envelope>`, a single-consumer, unbounded block (`W/Transports/Sending/SendingAgent.cs:49-53, 181-195`; `RetryBlock` is `new Block<Item>(1, Unbounded, ...)` in `jasperfx/src/JasperFx/Blocks/RetryBlock.cs:47`).
   - **Scheduled for later with a durable sender:** nothing is sent. The inbox row is the schedule (`:691-702`).
4. `completeFlushAsync` moves `_outstanding` to `_sent` (`:818-839`).

**The flush does not wait for the broker.** It returns once the envelope is posted to the agent's block. A failure inside `flushEnvelopeAsync` is logged and the envelope is "discarded" from memory (`:716-726`). Its outbox row is still there with this node's owner id, which matters in §4.

### Acknowledge, then delete

`SendingAgent.sendWithExplicitHandlingAsync` does `await _sender.SendAsync(envelope)` and then `await MarkSuccessfulAsync(envelope)` (`SendingAgent.cs:476-512`). Transports needing a callback use `ISenderCallback` instead (`:453-474`).

`DurableSendingAgent.MarkSuccessfulAsync` deletes the row (`W/Persistence/Durability/DurableSendingAgent.cs:302-305, 341-349`):

- It goes through `_deleteCoalescer` when `StoreOutgoingBatchSize > 1` (default 100, `W/DurabilitySettings.cs:256`). That coalescer is timer-free: a lone envelope is deleted immediately, and batches form only behind an in-flight flush (`W/Persistence/Durability/EnvelopeStoreCoalescer.cs` header remarks).
- Otherwise it goes through a `RetryBlock`.
- The SQL is `delete from wolverine_outgoing_envelopes WHERE id = ANY(@ids)` (`PG/PostgresqlMessageStore.cs:170-171, 704-711`).
- It runs on a **separate pooled connection with no transaction**. "Sent" is never written as a status: **the row is deleted.**

What "acknowledged" means is transport-defined: `ISender.SendAsync` returns when the transport's client returns. Whether that includes broker confirms depends on the transport.

### Send failures

`markFailedAsync` handles them (`SendingAgent.cs:564-609`):

- Sending-failure policies run first.
- At `Endpoint.FailuresBeforeCircuitBreaks` failures (default 3, `W/Configuration/Endpoint.cs:817`) the agent latches and a `CircuitWatcher` pings every `PingIntervalForCircuitResume` (default 1s, `:811`).
- While latched, envelopes go to `EnqueueForRetryAsync` (`DurableSendingAgent.cs:123-194`). That keeps up to `MaximumEnvelopeRetryStorage` (default 100, `Endpoint.cs:823`) in memory and calls `DiscardAndReassignOutgoingAsync(expired, overflow, AnyNode)`:
  - expired rows are deleted;
  - **overflow rows are released to owner 0** for any node to recover.
- On resume, the held envelopes are re-posted (`afterRestartingAsync`, `:268-300`).
- A permanently unsendable envelope (a serialization failure) is moved to the DLQ and its outbox row deleted (`:315-327`).

### If the process dies between commit and send

The row is committed with `owner_id = <this node's number>`, and nothing on this node will send it. Recovery runs on two paths:

1. **Ejection by the leader.**
   - Every node heartbeats `wolverine_nodes.health_check` every `HealthCheckPollingTime` (10s, `W/DurabilitySettings.cs:1037`).
   - The leader treats nodes with `health_check < now - StaleNodeTimeout` (1 min, `:1054`) as stale (`W/Runtime/Agents/NodeAgentController.HeartBeat.cs:203-207`).
   - After `StaleNodeEjectionThreshold` consecutive observations (2, `:1064`) it calls `DeleteAsync(nodeId, number)` (`NodeAgentController.HeartBeat.cs:601-668`). A follower may not eject the leader (`:642-645`).
   - That one command is `delete from wolverine_nodes where id=:id; update incoming set owner_id=0 where owner_id=:number and owner_id<>0; update outgoing set owner_id=0 where owner_id=:number and owner_id<>0;` (`PG/PostgresqlNodePersistence.cs:80-98`).
2. **The orphan sweep.** On its own timer, every `OrphanedMessageSweepPollingTime` (5s, `W/DurabilitySettings.cs:957`), not in Solo mode, `ReleaseOrphanedMessagesCommand` (`RDBMS/Durability/ReleaseOrphanedMessagesCommand.cs`):
   - reads `distinct owner_id` from both tables;
   - **then** reads live node numbers. The order matters (GH-3850, `:144-152`);
   - releases owners absent from `wolverine_nodes` with batched `update ... set owner_id=0 where owner_id in (<dead>)`, bounded by ctid. The cap is 5000 × 20 per cycle (`:227-277`; `W/DurabilitySettings.cs:968-975`).
   - Ancillary databases use a cached live-node list with a high-water mark (`:168-181`; `RDBMS/DurabilityAgent.cs:384-396`).
3. **Recovery.** Once a row is at `owner_id=0`, the normal recovery (§4) sends it again. The broker may then see a duplicate if the dead node had actually sent it before dying. That is **at-least-once.**

Two more release paths:

- A graceful shutdown drains, then releases ownership: `ReleaseAllOwnershipAsync(AssignedNodeNumber)` (`W/Runtime/WolverineRuntime.HostService.cs:882-900`).
- Solo mode releases everything at startup (`W/Runtime/Agents/NodeAgentController.StartLocally.cs:20`).

There is also a backstop for rows a live node owns but has lost track of:

- `OutboxStaleTime`, default 1h since 7.0 (60s under ServerlessWithOutbox): `W/DurabilitySettings.cs:280-315`.
- The bump is `update outgoing set owner_id=0 where owner_id != 0 and timestamp <= now-stale` (`RDBMS/Durability/BumpStaleOutgoingEnvelopesOperation.cs:24-30`).
- The outbox has no heartbeat, so this must be longer than any legitimate hold (`W/DurabilitySettings.cs:285-288`).

### ServerlessWithOutbox mode

- Rows are written with owner 0 (`W/DurabilitySettings.cs:390-392`).
- The flush sends inline, awaiting the broker with `InlineSendTimeout`, and deletes the sent rows in one batched delete per store (`W/Runtime/MessageContext.cs:422-585`).
- Unsent rows wait for an externally triggered `RunDurabilityPassAsync`, which takes a per-schema advisory lock (`PG/PostgresqlMessageStore.DurabilityPass.cs:26-37, 51+`).

---

## 4. Recovery: durability agents, polling, leader election, claiming

### One durability agent per message database

The agent is `RDBMS/DurabilityAgent.cs`, one `IAgent` per database.

- **Agent family.** `MessageStoreCollection` (`W/Persistence/MessageStoreCollection.cs:573-625`) and `MultiTenantedMessageStore`, for tenant databases (`W/Persistence/Durability/MultiTenantedMessageDatabase.Agents.cs:16-66`), are `IAgentFamily`s with scheme `wolverinedb`.
- **Assignment.** The **leader** assigns each database's agent to exactly one node with `DistributeEvenlyWithAffinity`, which follows the event-subscription agents of the same database (GH-3785).
- **Eligibility.** Only nodes publishing the durability capability, with the Durability workload, qualify (`MessageStoreCollection.cs:635-664`).
- **Re-evaluation.** Assignments are re-evaluated every `CheckAssignmentPeriod` (30s, `W/DurabilitySettings.cs:1095`).

The agent runs every command through a single-consumer `Block<IAgentCommand>` (`DurabilityAgent.cs:63-86`), so commands run sequentially per database. Its timers (`StartAsync`, `:101-220`):

| timer | period (default) | what |
|---|---|---|
| recovery | `ScheduledJobPollingTime` 5s, first run at 0.5–5s random | one `DatabaseOperationBatch`, a single transaction (`RDBMS/Polling/DatabaseOperationBatch.cs:51-178`), holding `CheckRecoverableIncomingMessagesOperation`, `CheckRecoverableOutgoingMessagesOperation` and `MoveReplayableErrorMessagesToIncomingOperation`, plus the stale bumps (`:399-433`) |
| orphan sweep | `OrphanedMessageSweepPollingTime` 5s | `ReleaseOrphanedMessagesCommand`, in its own transaction (`:142-157`) |
| handled cleanup | `HandledMessageCleanupPollingTime` 1 min | `DeleteExpiredHandledEnvelopesCommand` (`:173-177`) |
| DLQ expiration | 1 h | `DeleteExpiredDeadLetterMessagesOperation` (`:162-171`) |
| dedup cleanup | 5 min | only when deduplication is on (`:183-198`) |
| node record pruning | 1 h, main store only | `:202-212` |
| scheduled job poll | 5s | see §8 |

Settings are in `W/DurabilitySettings.cs:945-1003`. `RecoveryBatchSize` is 100 (`:945`).

### Outgoing recovery

1. **Poll.** `select distinct destination from outgoing where owner_id = 0` (`RDBMS/Durability/CheckRecoverableOutgoingMessagesOperation.cs:31-35`). For each destination whose sending agent on this node is not latched, it yields `RecoverOutgoingMessagesCommand` (`:46-71`).
2. **Run.** `RecoverOutgoingMessagesCommand` (`W/Persistence/Durability/RecoverOutgoingMessagesCommand.cs:21-48`) runs on a per-destination `RecoveryLanes` lane. A lane still busy is skipped (GH-5587).
3. **Claim.** `DestinationRecovery.RecoverOutgoingAsync` and `claimOutgoingAsync` (`W/Persistence/Durability/DestinationRecovery.cs:169-271`):
   1. `LoadOutgoingAsync(destination)` = `select ... where owner_id = 0 and destination = @destination LIMIT 100`, with **no ORDER BY** (`PG/PostgresqlMessageStore.cs:713-717`).
   2. Split into expired and good.
   3. `DiscardAndReassignOutgoingAsync(expired, good, nodeNumber)`. With a non-zero node this is `_discardAndClaimOutgoingSql`: `delete ... where id = ANY(@ids); update outgoing set owner_id=@node where id = ANY(@rids) and owner_id = 0` (`PG/PostgresqlMessageStore.cs:170-181, 693-702`).
   4. **Read back** only what this node actually owns: `select ... where owner_id=@node and id in (...)` (`RDBMS/MessageDatabase.OutboxScheduledMessages.cs:64-81`). This is GH-6215. The conditional update plus the read-back is the multi-node claim.
4. **Send.** Each claimed envelope goes to `sendingAgent.EnqueueOutgoingAsync`. The success path deletes the row as in §3. On an exception, the rest are released back to owner 0 (`DestinationRecovery.cs:183-235, 273-292`).

### Incoming recovery

1. **Poll.** `select received_at, count(*) from incoming where status='Incoming' and owner_id=0 group by received_at` (`RDBMS/Durability/CheckRecoverableIncomingMessagesOperation.cs:31-35`).
   - Exclusive and leader-pinned listeners, and global-partition companion queues, are skipped. They recover their own inbox on the listening node (`ListenerInboxRecovery`; `:57-69`).
   - Other listeners get a `RecoverIncomingMessagesCommand` (`:85-92`).
2. **Load a page.** `select ... where owner_id=0 and status='Incoming' and received_at=:address limit :limit` (`PG/PostgresqlMessageStore.cs:173-174, 719-726`).
3. **Claim with `FOR UPDATE SKIP LOCKED`** (`PG/PostgresqlMessageStore.cs:739-785`, GH-5073):

   ```sql
   with claimable as materialized (
     select target.id, target.received_at from incoming target
     join unnest(@ids,@uris) as due(id, received_at) on ...
     where target.owner_id = 0 and target.status = 'Incoming'
     for update of target skip locked)
   update incoming target set owner_id = @owner[, timestamp = now()]
   from claimable where ... and target.owner_id = 0
   returning target.id, target.received_at
   ```

4. **Hand to the listener.** Claimed envelopes go to `circuit.EnqueueDirectlyAsync`. On failure the remainder is released to owner 0 (`DestinationRecovery.cs:56-163`).

**Recovered inbox messages run on the node that holds that database's durability agent**, not on the node that received them.

### Leader election

- `pg_try_advisory_lock(<hash of schema name>)` is a **session-scoped** lock on a dedicated, long-lived `NpgsqlConnection` (`PG/PostgresqlNodePersistence.cs:43, 403-416`; the `AdvisoryLock` class starts at `:469`).
- Every heartbeat tick calls `TryAttainLeadershipLockAsync` (`NodeAgentController.HeartBeat.cs:293-299`).
- The scheduled-message poll uses a separate, **transaction-scoped** `pg_try_advisory_xact_lock(ScheduledJobLockId)`. That id is a per-schema hash under Marten (`WM/WolverineOptionsMartenExtensions.cs:394`; `PG/PostgresqlMessageStore.cs:854-855`).

### Concurrency safety

1. In steady state exactly one node runs a given database's recovery. That comes from **agent assignment, not a lock.**
2. If two overlap during a reassignment, the claims are race-safe:
   - **Outgoing:** conditional `UPDATE ... AND owner_id = 0` plus read-back.
   - **Incoming:** a `SKIP LOCKED` CTE plus `RETURNING`.
3. There is no advisory lock around outgoing or incoming recovery, and no lease or heartbeat on individual rows:
   - Ownership is the node number.
   - Liveness is the node table.
   - Two optional backstops: `InboxStaleTime` (default 1h, heartbeat-renewed while a node holds the message: `W/DurabilitySettings.cs:490-514`) and `OutboxStaleTime`.
4. **A stale node that resumes is fenced.** On a durable inbox commit, `AssertNotHandledElsewhere` counts Handled rows for the identity that this execution did not write. If there are any, it adds a `DuplicateIncomingEnvelopeException` and Marten rolls back (`WM/Persistence/Operations/AssertNotHandledElsewhere.cs:1-60`; `M/Internal/Sessions/AutoClosingLifetime.cs:207-220`).
   - There is no equivalent fence on the outbox: a resumed node can still send an envelope that was already recovered and sent elsewhere. Again, at-least-once.

---

## 5. Delivery guarantees and ordering

### Guarantee: at-least-once

The outbox row is committed with the business data. A send is followed by a non-transactional delete:

- A crash between send and delete gives a re-send.
- So does a delete that fails: logged as "A later durability pass may send it again" (`DurableSendingAgent.cs:406-419`; `MessageContext.cs:569-585`).

On the inbox side, deduplication by envelope id makes processing effectively once per id, within the `KeepAfterMessageHandling` window (§6). There is no exactly-once claim.

### Ordering: the outbox gives none

Within one node and one destination, a commit's envelopes are posted in order to a single-consumer block (`MessageContext.cs:309-376`, `SendingAgent.cs:53`). But nothing preserves order across failures or nodes:

- A failed send is re-posted to the back of the block (`SendingAgent.cs:608`) or held in a latched queue.
- Recovery reads `LIMIT 100` with no `ORDER BY` (`PG/PostgresqlMessageStore.cs:716`), and the claim read-back has no order either (`RDBMS/MessageDatabase.OutboxScheduledMessages.cs:72-75`).
- Concurrent commits on different nodes interleave at the broker.
- There is no sequence column to order by (§1).

### Ordering is a receive-side feature

| mechanism | effect | where |
|---|---|---|
| `Sequential()` | `MaxDegreeOfParallelism = 1` on one listener. In-order on one node only | `W/Configuration/ListenerConfiguration.cs:382-390` |
| `ListenWithStrictOrdering()` | `ListenerScope.Exclusive` + MaxDoP 1 + `ListenerCount` 1. One node cluster-wide. Refused for local queues, with the reason in the message | `ListenerConfiguration.cs:240-256` |
| `ListenerScope` | `CompetingConsumers` (default), `Exclusive`, `PinnedToLeader` | `W/Configuration/Endpoint.cs:126-144, 439` |
| local partitioned processing | `ShardedExecutionBlock`: N single-consumer slots, slot = `hash(GroupId) % N`. Messages with no group go to a random slot. Exempt types get a parallel lane | `W/Runtime/Partitioning/ShardedExecutionBlock.cs:20-41`, `PartitionedMessagingExtensions.cs:51-61` |
| sharded publishing | `SlotForSending`: `hash(GroupId) % slots` picks a destination queue or topic | `PartitionedMessagingExtensions.cs:26-39` |
| global partitioning | `GlobalPartitionedMessageTopology`: N external slot queues, each an **exclusive** listener (`PartitionedMessageTopology.cs:121`) bridged into a companion durable local queue. A group's messages run on one node, in one partition | `W/Runtime/Partitioning/GlobalPartitionedMessageTopology.cs` |
| group id | `Envelope.GroupId` is in the serialized headers (`EnvelopeSerializer.cs:514`) and the `group_id` column. `MessagePartitioningRules.DetermineGroupId` can infer it, for example from saga id or tenant | `W/Runtime/Partitioning/MessagePartitioningRules.cs` |

An oddity in the no-group-id fallback: `Random.Shared.Next(1, numberOfSlots) - 1` yields `0..N-2`, so the last slot never receives an ungrouped message (`PartitionedMessagingExtensions.cs:33, 56`).

---

## 6. Inbox

### Persisting what a durable endpoint receives

`DurableReceiver.receiveOneAsync` (`W/Runtime/WorkerQueues/DurableReceiver.cs:2042-2196`):

1. `OwnerId = AssignedNodeNumber`, then `_inbox.StoreIncomingAsync(envelope)` (`:2134-2137`). This is coalesced: `StoreIncomingBatchSize` 100 (`W/DurabilitySettings.cs:245`).
   - Postgres batches use `unnest` arrays at fixed arity (`PG/PostgresqlMessageStore.BatchedInserts.cs:8-33`).
2. **The broker delivery is acked after the inbox write and before execution** (`:2178-2188`, GH-4026).
3. If the listener is latched, the row is persisted with owner 0 and the delivery is deferred back to the broker (`:2044-2092`).

### Deduplication by message id

- The inbox PK on `id` (or `(id, received_at)`) rejects a redelivery.
- Postgres `23505` is mapped to `DuplicateIncomingEnvelopeException` (`PG/PostgresqlMessageStore.cs:226-235`; `RDBMS/MessageDatabase.Incoming.cs:619-657`).
- The duplicate is logged at Information and the delivery is settled. Past `MaximumBrokerRedeliveries` it is dead-lettered instead (`DurableReceiver.cs:2198-2240`).
- The window is however long the row exists: Handled rows are kept for `KeepAfterMessageHandling` (5 min, `W/DurabilitySettings.cs:753`) through `keep_until`.
- The cleanup is batched by ctid: `delete ... where status='Handled' and ctid in (select ctid ... where keep_until <= :now limit 5000)`, at most 20 batches per minute (`PG/PostgresqlMessageStore.cs:252-262`; `W/DurabilitySettings.cs:761-776`).
- Under inbox partitioning, the insert refuses an identity already present in the handled partition, and a short row count signals the duplicate (`RDBMS/MessageDatabase.Incoming.cs:666-681`).

### Tying the inbox to the handler's Marten transaction

`DocumentSessionOutboxCommit.StartSave` (`RDBMS/Outbox/DocumentSessionOutboxCommit.cs:53-85`) returns a `PendingInboxMark` when all of these hold:

- the envelope came in through a listener;
- it was persisted in the inbox;
- it is not already Handled;
- it was not rescheduled;
- the row lives in this session's database.

`FlushOutgoingMessagesOnCommit` then queues the mark into the **same Marten batch**:

- `update incoming set status='Handled', keep_until=?, owner_id=0 where id=? and received_at=? [and status <> 'Handled']`
- Under partitioning it becomes a DELETE plus an UPDATE.
- (`RDBMS/MessageDatabase.Incoming.cs:350-418`; `WM/FlushOutgoingMessagesOnCommit.cs:42-46`)

**So "handled", the business writes and the outgoing rows commit atomically.**

`DurableReceiver` then skips its own mark-as-handled because `Status == Handled` (`DurableReceiver.cs:767-774, 347-351`). Without a transactional handler, the receiver marks the row after completion:

- coalesced: `MarkAsHandledBatchSize` 100 (`:386-392`);
- retried indefinitely with backoff up to 30s (GH-4664, `:365-384`).

### The durable local queue path

1. A publish to a durable local queue inside a Marten handler writes an *incoming* row into the same batch (§2).
2. After commit, `DurableLocalQueue.EnqueueOutgoingAsync` puts it straight into this node's in-memory receiver (`W/Transports/Local/DurableLocalQueue.cs:603-623`).
3. If the queue is full or latched at enlist time, the row is written with owner 0 and **left for recovery** (`ChooseInboxOwner`, `:592-601`, GH-5586).
4. The receiving handler's own Marten transaction marks it Handled as above.

### Logical deduplication (newer)

`[Deduplicated]` uses `wolverine_deduplication` (or the hashed table) with `DeduplicationWindow` 24h (`W/DurabilitySettings.cs:888`):

- In a Marten chain, the claim is an `IStorageOperation` INSERT in the same batch (`WM/Persistence/Operations/ClaimDeduplicationId.cs:47-68`).
- The PK arbitrates: INSERT-or-fail, never SELECT-then-INSERT (`RDBMS/DatabaseConstants.cs:167-180`).
- An optimistic pre-check is available as a batched query (`WM/MartenDeduplication.cs:30-71`).
- Postgres uses `on conflict do nothing` for the claim (`PG/PostgresqlMessageStore.cs:268`).

### Eager idempotency

`MartenEnvelopeTransaction.TryMakeEagerIdempotencyCheckAsync` (`WM/MartenEnvelopeTransaction.cs:99-139`):

1. Begins the session transaction early.
2. Inserts a `Handled` inbox row on the session connection **before the handler runs**. A unique violation means "already handled".
3. Queues `select 1` so that `SaveChangesAsync` commits even when the handler saves nothing.

The cost is one extra round trip, and the transaction is held open for the handler's duration.

---

## 7. Failure handling

- **Retry policies.** `FailureRuleCollection`: the default maximum is 3 attempts, which synthesizes a requeue rule (`W/ErrorHandling/FailureRuleCollection.cs:26-50`). The continuations are in `W/ErrorHandling/`:
  - `RetryInlineContinuation` re-executes in memory. A failed attempt's outstanding envelopes are cleared by `ResetForInlineRetryAsync` (`MessageContext.cs:1409-1425`).
  - `ScheduledRetryContinuation` and `RequeueContinuation`.
  - `MoveToErrorQueue`.
- **Rollback.** A failed handler never commits the Marten session, so the queued outgoing rows, the inbox mark and the dedup claim all vanish. `MartenEnvelopeTransaction.RollbackAsync` is a no-op (`WM/MartenEnvelopeTransaction.cs:57-60`).
- **Scheduled retry.** `MessageContext.ReScheduleAsync` (`MessageContext.cs:923-955`):
  - It uses native broker scheduling if the listener supports it.
  - Otherwise it calls `RescheduleExistingEnvelopeForRetryAsync`: `update incoming set execution_time=@time, status='Scheduled', attempts=@attempts, owner_id=0, body=@body ...`, with insert-if-missing logic (`RDBMS/MessageDatabase.Scheduled.cs:58, 110-160`).
  - The retry is then fired by the scheduled poller (§8).
- **Dead letters.** `MoveToDeadLetterQueueAsync` (`MessageContext.cs:1007-1044`):
  - A native broker DLQ is used if one is enabled.
  - Otherwise `MoveToDeadLetterStorageAsync`: one transaction that deletes the inbox row and inserts the dead-letter row, plus any fault messages, outgoing or incoming, in the same transaction (`RDBMS/MessageDatabase.Incoming.cs:162-227`).
- **Replay.** Mark `replayable = true` with the admin APIs or `wolverine storage replay`. The next recovery batch then runs `MoveReplayableErrorMessagesToIncomingOperation` (`RDBMS/Durability/MoveReplayableErrorMessagesToIncomingOperation.cs:20-66`):
  1. `insert into incoming select body, id, 'Incoming', 0, ... from dead_letters where replayable`
  2. Record history in `wolverine_dead_letter_history`.
  3. Delete the dead letters, limited to those just copied (GH-5395).
  4. Inbox recovery then picks them up.
- **Interaction with the outbox.**
  - A transport send failure never moves to the DLQ, except for serialization failures, which are unsendable (`DurableSendingAgent.cs:315-327`).
  - Otherwise the row stays and is retried or recovered.
  - Cascading messages from a failed handler are never written, so the outbox gets no message from a failed attempt.

---

## 8. Scheduled and delayed messages

### Where they are stored

They are always rows in `wolverine_incoming_envelopes` with `status='Scheduled'`, `owner_id=0` and `execution_time`.

- **Scheduled local message:** route-time `Status=Scheduled` (`W/Runtime/Routing/MessageRoute.cs:249-256`).
- **Scheduled external send without native broker scheduling:** wrapped by `ForScheduledSend` (`W/Runtime/Scheduled/EnvelopeScheduleExtensions.cs:9-26`) into a `scheduled-envelope` addressed to `local://durable`.
  - The whole inner envelope is the wrapper's body.
  - The wrapper id is derived from the real envelope id, so cancel-by-id works (`MessageRoute.cs:257-262`).
  - When it fires, `ScheduledSendEnvelopeHandler` forwards the inner envelope as `Outgoing` (`W/Runtime/Scheduled/ScheduledSendEnvelopeHandler.cs:13-36`). That forward goes through the normal outbox.
- **Native broker scheduling** (for example Azure Service Bus) is used when the sender supports it. Cancellable handles go in `wolverine_native_scheduled` (`RDBMS/DatabaseConstants.cs:271-282`).

### How they are fired

- **Main and ancillary stores:** every Balanced serving node with the Messaging workload polls (`W/Runtime/WolverineRuntime.Agents.cs:402-424`; `RDBMS/MessageDatabase.cs:689-715`).
- **Tenant databases:** only the node that holds that database's durability agent polls them (GH-3376).

Each poll is `pollOneScheduledBatchAsync` (`PG/PostgresqlMessageStore.cs:828-928`):

1. Open a connection and begin a transaction.
2. `pg_try_advisory_xact_lock(ScheduledJobLockId)`. A losing node simply returns.
3. `select ... where status='Scheduled' and execution_time <= @now order by execution_time LIMIT 100` (`:819-826`).
4. Under partitioning, discard superseded rows.
5. Promote with `update ... set owner_id=@owner, status='Incoming' from unnest(@ids,@uris) ... where status='Scheduled' and execution_time <= @now returning id, received_at`. The `RETURNING` decides what this poll actually won (GH-6190).
6. Commit.
7. `runtime.EnqueueDirectlyAsync` executes the messages **on this node**.

`ScheduledMessageDrain` loops while the batches come back full (GH-6002, `:828-834`).

The poll transaction must stay short because of Marten's gap-liveness rule (comment at `:846-853`): any open transaction older than a sequence gap is treated as a possible reserver of that gap.

---

## 9. Multi-tenancy

### Database per tenant

- `MartenMessageDatabaseSource` creates one `PostgresqlMessageStore` per Marten tenant **database**, not per tenant id (`WM/MartenMessageDatabaseSource.cs:29-33`).
- These are wrapped in `MultiTenantedMessageStore` (`W/Persistence/Durability/MultiTenantedMessageStore.cs`).
- Every tenant database has its own `wolverine_*` tables. Node tables exist only in the main store (`PG/PostgresqlMessageStore.cs:1236`).

### Writes in a tenant session

`MartenEnvelopeTransaction` resolves `Store` to the *main* `PostgresqlMessageStore` (`DocumentSessionOutboxSupport.TryResolveMessageStore`, `RDBMS/Outbox/DocumentSessionOutboxSupport.cs:19-27`). But the `IStorageOperation` executes on the **session's own connection**, which is the tenant's database, and uses the schema-qualified table name. So the row lands in the tenant database, atomically with the tenant's data.

Actor reminder tables live only in the main database and are not written in tenant sessions (`WM/MartenEnvelopeTransaction.cs:88-97`).

### Post-send deletes and other outbox operations

These go through `MultiTenantedMessageStore`, grouped by `envelope.TenantId` and resolved to a database (`MultiTenantedMessageStore.cs:734-830`). Since GH-4435 a group that fails to resolve throws rather than being swallowed (`:740-748, 806-813`).

### Recovery

- **One durability agent per tenant database.** `MultiTenantedMessageStore.AllKnownAgentsAsync` refreshes the tenant source and returns every database's URI. The leader spreads them evenly across capable nodes (`MultiTenantedMessageDatabase.Agents.cs:16-66`).
- Each agent's recovery only touches its own database, and `RecoverOutgoingMessagesCommand` is constructed with that database (`RDBMS/Durability/CheckRecoverableOutgoingMessagesOperation.cs:68`).
- **Orphan sweep in tenant and ancillary databases.** These databases have no node table, so the sweep takes live node numbers from the main store through `ActiveNodeNumberCache`, bounded by a high-water mark (`RDBMS/DurabilityAgent.cs:377-396`).
- **Ejection does not reach tenant databases.** `DeleteAsync` releases owners only in the main database's tables (`PG/PostgresqlNodePersistence.cs:93-94`). Tenant and ancillary databases depend on the 5s orphan sweep.

### Ancillary stores

- A second Marten store (`IntegrateWithWolverine` on an ancillary store, `WM/AncillaryWolverineOptionsMartenExtensions.cs`) gets its own message store, Role=Ancillary.
- `OutboxedSessionFactory<T>.MessageStore = runtime.FindAncillaryStoreForMarkerType(typeof(T))` (`WM/Publishing/OutboxedSessionFactory.cs:16-22`).
- The durable local queue stamps the receiving handler's ancillary store onto `envelope.Store`, so the inbox row is in the database the handler's transaction uses (`W/Transports/Local/DurableLocalQueue.cs:661-684`).
- The mark-as-handled resolves which store's table holds the row (`RDBMS/Outbox/DocumentSessionOutboxCommit.cs:74-100`).

---

## 10. Local messages vs external transports

Both kinds go through the same `IEnvelopeTransaction`, but they go to **different tables**:

| | durable local queue (`local://`, durable) | external durable endpoint |
|---|---|---|
| row written in commit | `wolverine_incoming_envelopes`, status Incoming (or Scheduled), owner = this node, or 0 if the queue is full | `wolverine_outgoing_envelopes`, owner = this node, or 0 if latched |
| after commit | enqueued straight into this node's `DurableReceiver` (`DurableLocalQueue.cs:603-623`) | posted to the `DurableSendingAgent`, sent, then the row is DELETEd |
| completion | the row becomes Handled (in the receiving handler's Marten tx, or by `DurableReceiver`), then is deleted by cleanup after `keep_until` | the row is deleted after send |
| crash recovery | inbox recovery (§4) | outbox recovery (§4) |

Routing for a non-durable local queue (`BufferedLocalQueue`) is in-memory only and is filtered out of the transaction (`MessageBus.cs:497-517`, `Envelope.Internals.cs:710-723`).

### Cascades from the aggregate handler workflow (`[AggregateHandler]`/`[WriteAggregate]`)

1. The handler returns events, which are appended to the stream through `IEventStream`, plus messages. The messages are captured by `CaptureCascadingMessages`, which calls `context.EnqueueCascadingAsync` (`W/Runtime/Handlers/CaptureCascadingMessages.cs:65`).
2. That runs **before** `DocumentSessionSaveChanges` (`HandlerChain.cs:816-829`). So each cascade becomes a queued `StoreOutgoingEnvelope` or `StoreIncomingEnvelope` operation in the same session as the appended events, and commits in the same batch.
3. **Optional "fast event forwarding"** (`UseFastEventForwarding`): `PublishIncomingEventsBeforeCommit.BeforeSaveChangesAsync` publishes every pending event as a message through the same context (`WM/PublishIncomingEventsBeforeCommit.cs:16-27`). That puts them in the outbox in the same transaction.
4. **Event subscriptions and async projections** use the side-effect path instead (§2, `MartenToWolverineOutbox`).

---

## 11. Operational surface

### Metrics

`PersistenceMetrics` registers ObservableGauges per database (`W/Persistence/PersistenceMetrics.cs:16-66`):

- `wolverine.inbox.count`
- `wolverine.outbox.count`
- `wolverine.scheduled.count`
- saga counts

The names are in `W/MetricsConstants.cs:34-36`.

- **Sampling.** A single node-wide sequential `PersistenceMetricsSweeper` samples them (`RDBMS/DurabilityAgent.cs:105-112`).
- **Counts on Postgres.** They come from `pg_class.reltuples` estimates, with exact counts below a threshold (`PG/PostgresqlMessageStore.cs:581-658`).
- **Health check.** `DurabilityAgent.CheckHealthAsync` and `DurabilityHealthSignals` (`RDBMS/DurabilityAgent.cs:445-467`) report health from:
  - poll failures;
  - stuck poll cycles;
  - DLQ growth per minute;
  - thresholds in `W/DurabilitySettings.cs:1686-1700`.

### Retention and cleanup

| what | rule | where |
|---|---|---|
| Handled inbox rows | `KeepAfterMessageHandling` 5 min, swept every 1 min, 5000 × 20 per cycle | `W/DurabilitySettings.cs:753-776` |
| dead letters | `DeadLetterQueueExpiration` 10 days, when enabled; `ArchivedDeadLetterRetention` | `:1640, :1666` |
| dedup claims | `expires`, swept every 5 min | — |
| node records | 5 days / 10,000 rows | `:1079-1088` |
| outbox rows | **no retention**: deleted on send, or discarded at recovery when `deliver_by` has passed | — |

### CLI

`wolverine storage <action>` (`W/Persistence/StorageCommand.cs:12-20`):

- `counts`, `clear`, `rebuild`, `release` (release ownership), `replay` (`-t` exception type)
- `flush` (a durability pass, `-d` max seconds, `-b` batch size)

There is also `ClearHandledCommand` (`W/Persistence/ClearHandledCommand.cs`).

### Admin APIs used by CritterWatch

- `IMessageStoreAdmin` (`W/Persistence/Durability/IMessageStoreAdmin.cs`)
- `IDeadLetters` and `DeadLetterManagement/*`: query, fingerprint, replay, archive and edit-and-replay
- `ScheduledMessageManagement/*`: query, cancel and reschedule by id, type or group id
- `RDBMS/MessageDatabase.DeadLetterAdminService.cs`
- `RDBMS/MessageDatabase.Admin.cs`

---

## 12. What it costs per command

This is the Balanced mode, Marten-transactional handler case.

### Statements inside the commit

All of these are in the same `NpgsqlBatch` page, so they add **0 round trips**:

- one `INSERT` into outgoing per external durable message;
- one `INSERT` into incoming per durable-local or scheduled message;
- for a message that arrived on a durable endpoint:
  - one `UPDATE` marking it Handled (DELETE + UPDATE under partitioning);
  - one `SELECT count` fence (`AssertNotHandledElsewhere`);
- one `INSERT` dedup claim when `[Deduplicated]`.

The only way the commit gains a round trip is the operation count crossing 500 (`M/StoreOptions.cs:900`).

### Before the handler

- **Durable broker endpoint:** +1 round trip for the inbox `INSERT`, before the broker ack. It is coalesced across concurrent receives on the endpoint, up to 100.
- **Eager idempotency:** +1 round trip on the session connection, and the transaction opens early.

### After the commit

- **Per external envelope:** one broker send, then the `DELETE ... = ANY(@ids)`.
  - That delete is coalesced per sending agent and database lane (up to 100).
  - It is not timer-based, so at low concurrency it is about 1 round trip per envelope; under load it is far fewer.
  - It uses a separate pooled connection and autocommit.
- **Per durable local message:**
  - the receiving handler's own commit carries its Handled `UPDATE` (+0);
  - with no transactional receiver, it is a coalesced `UPDATE` (+1, batched up to 100);
  - later, an amortized cleanup `DELETE`.

### Background costs per database

Each of these is one transaction:

| what | when | cost |
|---|---|---|
| recovery batch | every 5s, on one node | 3 statements, empty index-only scans thanks to the partial indexes |
| orphan sweep | every 5s | 2 `distinct owner_id` reads + 1 node read |
| scheduled poll | every 5s, on every serving node for main/ancillary stores | an advisory-lock attempt |
| heartbeat | every 10s, per node | an `UPDATE` |

### Allocation notes in comments

- `EnvelopeSerializer.writeSingle` writes the body straight from `env.Body`, avoiding a full payload copy per durable inbox insert (GH-4333, `EnvelopeSerializer.cs:476-481`).
- The header count is back-patched instead of allocating a second stream (`:464-467`).
- Default accepted content types skip a `string.Join` (GH-4323, `:501-507`).
- `PersistOutgoingBeforeCompletionAsync` keeps its checks out of the async state machine, because that closure cost 24 B per `InvokeAsync` (GH-6178, `MessageContext.cs:752-755`).
- The requested-reply assertion is skipped to avoid a state machine per message (GH-4322, `MessageContext.cs:641-647`).
- Fixed-arity `unnest` batched inserts: 7–9 parameters instead of about 900, measured at about 1.35× (GH-4320, `PG/PostgresqlMessageStore.BatchedInserts.cs:8-33`).

Each outgoing row allocates a fresh `byte[]` for the whole envelope (headers + body), separate from the serialized message bytes.

---

## Wolverine outbox in one table

| aspect | Wolverine on Marten/PostgreSQL |
|---|---|
| **storage** | `wolverine_outgoing_envelopes(id uuid PK, owner_id int, destination, deliver_by, body bytea = binary envelope (headers + serialized message), attempts, message_type, timestamp)`. Durable-local and scheduled messages are rows in `wolverine_incoming_envelopes(id, status Incoming/Scheduled/Handled, owner_id, execution_time, received_at, keep_until, group_id, body, ...)`. DLQ is `wolverine_dead_letters`. Partial indexes on the owner=0 / status slices. No sequence column |
| **write path** | `MessageContext.EnlistInOutbox(MartenEnvelopeTransaction)`. Each durable publish becomes a Marten `IStorageOperation` INSERT queued into the session's unit of work. Hooks come from an `IDocumentSessionListener` (`FlushOutgoingMessagesOnCommit`), not an `ITransactionParticipant` |
| **relay trigger** | In-process, immediately after commit (`AfterCommitAsync` → `FlushOutgoingMessagesFromPipelineAsync`). Posted to a per-destination single-consumer sending agent. Row DELETEd after the transport's `SendAsync` returns. No polling on the happy path |
| **recovery** | One durability agent per database, assigned by the leader. Every 5s it polls `owner_id = 0` rows by destination or listener, claims and sends or enqueues. Dead nodes: the leader ejects after 2 × missed heartbeats (1 min stale) and sets `owner_id=0`; the 5s orphan sweep releases owners absent from `wolverine_nodes`. Backstops `OutboxStaleTime`/`InboxStaleTime` 1h |
| **multi-node claiming** | Node-number ownership. Leader election by session `pg_try_advisory_lock(hash(schema))`. Outbox claim `UPDATE ... SET owner_id=@node WHERE id = ANY(@ids) AND owner_id = 0` + read-back. Inbox claim `FOR UPDATE SKIP LOCKED` CTE + `RETURNING`. Scheduled poll `pg_try_advisory_xact_lock`. No per-row lease |
| **ordering** | None guaranteed by the outbox (recovery has no ORDER BY; retries go to the back). Receive-side only: `Sequential()` (one node), `ListenWithStrictOrdering()` (exclusive, one node cluster-wide), GroupId-sharded local slots, global partitioning with exclusive slot listeners |
| **inbox / idempotency** | Inbox PK on envelope id rejects redeliveries (23505 → `DuplicateIncomingEnvelopeException`) while the Handled row lives (`KeepAfterMessageHandling` 5 min). The mark-as-handled UPDATE rides the handler's Marten batch, with a handled-elsewhere fence. Optional logical dedup table (`[Deduplicated]`, 24h) claimed in the same batch. Optional eager idempotency (Handled row before the handler) |
| **retries and DLQ** | Failure rules, default 3 attempts: inline retry (in memory), scheduled retry (inbox row → Scheduled), requeue, DLQ (one tx: delete inbox row + insert `wolverine_dead_letters`). Replay = set `replayable`, then the next recovery batch moves rows back to Incoming. Outbox send failures: circuit breaker after 3, latched queue of 100, overflow released to owner 0. Unsendable → DLQ |
| **scheduling** | Inbox rows `status='Scheduled'`. External sends without native scheduling are wrapped as `scheduled-envelope` to `local://durable`. Fired by a 5s poll under a transaction-scoped advisory lock, promoted with `UPDATE ... RETURNING`, run on the polling node. Native broker scheduling when available |
| **tenancy** | Database per tenant = a full `wolverine_*` table set per tenant database. The outbox row is written on the tenant session's connection. One durability agent per tenant database, spread by the leader. Tenant databases rely on the orphan sweep with live node numbers from the main store. Ancillary Marten stores get their own message store |
| **round trips added** | Commit: **0** (same `NpgsqlBatch`, 500-op pages). After commit: +1 coalesced DELETE per sent batch (plus broker I/O). Durable receive: +1 coalesced inbox INSERT before ack. Non-transactional completion: +1 coalesced mark-handled. Eager idempotency: +1 |

---

## What a JVM store would need to reproduce this

Each statement below is written to be testable.

### Storage

1. An outgoing table keyed by envelope id with `owner_id int NOT NULL`, where `0` means any node, plus `destination` and `deliver_by`. Partial indexes on `(destination) WHERE owner_id = 0` and `(owner_id) WHERE owner_id <> 0`.
   - *Test:* `EXPLAIN` of the recovery poll and of the dead-owner release use those indexes on a table of mostly owned rows.
2. An incoming table keyed by envelope id (optionally plus `received_at`) with `status ∈ {Incoming, Scheduled, Handled}`, `owner_id`, `execution_time` and `keep_until`. It holds received messages, durable local messages and scheduled messages alike.
   - *Test:* inserting the same id twice raises a unique violation that surfaces as a typed "duplicate envelope" error.
3. The envelope body is self-describing: headers (id, type, destination, tenant, correlation, group id, dedup id, scheduled time, deliver-by, attempts) plus the serialized message.
   - *Test:* an envelope rebuilt from `body` alone equals the original, including every header.

### Writing in the business transaction

4. A durable publish inside a unit of work queues an INSERT operation into the store's own batch. Nothing is written at publish time.
   - *Test:* with a statement counter, publishing three messages then committing sends exactly one batch with the document and event writes plus three outbox INSERTs, in one transaction and one round trip.
   - *Test:* rolling back the unit of work leaves no outbox rows.
5. Messages returned by a handler are enqueued before the handler's commit, so they ride the same transaction.
   - *Test:* an exception thrown by the commit leaves neither the events nor the cascaded rows.
6. The unit of work exposes a before-save hook, to queue extra statements, and an after-commit hook, which is never called on rollback.
   - *Test:* the after-commit hook never fires when the batch fails.

### Relay

7. After commit, the envelopes are handed to an in-process per-destination sender **in commit order**, and the commit call does not wait on the broker.
   - *Test:* commit latency is unaffected by a slow broker.
   - *Test:* a commit's envelopes reach one destination in publish order when nothing fails.
8. A row is deleted only after the transport accepts the send. The delete is idempotent, coalesced, and not timer-delayed.
   - *Test:* with the broker down, rows remain.
   - *Test:* a lone send deletes its row within one database round trip.
9. N consecutive send failures latch the destination. While latched:
   - new rows are written with `owner_id=0`;
   - in-memory retries are bounded;
   - overflow is released to `owner_id=0`.
   - *Test:* the overflow rows are released when the bound is exceeded.

### Recovery and ownership

10. Every process registers a node row that gets a monotonically increasing node number and heartbeats it. Owned rows carry that number.
    - *Test:* a restarted process gets a new number, and its predecessor's rows become recoverable.
11. A dead node's rows are released by **both** of these:
    - the leader ejecting a node whose heartbeat is older than a timeout for K consecutive checks, which deletes the node row and sets `owner_id=0` in the same command;
    - an independent sweep that reads the owners present in the tables **before** reading the live node list, and releases owners that are not live.
    - *Test:* a node registering between the two reads is never released (the GH-3850 order).
12. Recovery claims outgoing rows with `UPDATE ... SET owner_id=:me WHERE id = ANY(:ids) AND owner_id = 0`, then sends only the rows read back with `owner_id = :me`.
    - *Test:* two recoverers on the same destination never send the same id.
13. Recovery claims incoming rows with a `FOR UPDATE SKIP LOCKED` CTE plus `UPDATE ... RETURNING`.
    - *Test:* concurrent claims never deadlock (40P01) and never double-claim.
14. Exactly one recovery agent per database is assigned cluster-wide. Leadership comes from a session-scoped `pg_try_advisory_lock` on a dedicated connection.
    - *Test:* killing the leader's connection hands leadership to another node within one heartbeat.
15. Expired rows (`deliver_by < now`) are deleted at recovery, never sent.

### Inbox and idempotency

16. A durable receiver writes the inbox row before acknowledging the broker.
    - *Test:* a crash after the write but before the ack, followed by redelivery, is refused as a duplicate.
17. When the handler commits through the store, the mark-as-handled `UPDATE ... SET status='Handled', keep_until=:t, owner_id=0 WHERE id=:id AND status <> 'Handled'` is in the same batch as the handler's writes, together with a fence that fails the commit if another execution already marked it Handled.
    - *Test:* a stale node resuming after its message was recovered and handled elsewhere rolls back.
18. Handled rows are kept for a window (5 min by default) and deleted in bounded batches.
    - *Test:* a redelivery inside the window is refused; one after it is processed again.
19. Optional logical deduplication is an INSERT into a claims table keyed by the application id, in the same transaction, with an expiry.
    - *Test:* two concurrent commands with one dedup id produce exactly one committed effect.

### Failures, scheduling, tenancy, ordering

20. Moving a message to the DLQ deletes its inbox row and inserts the dead letter in one transaction. Replay copies `replayable` dead letters back to Incoming and deletes only the copied ones.
    - *Test:* a dead letter marked replayable during the replay is neither lost nor duplicated.
21. Scheduled messages are inbox rows `status='Scheduled'`. A poller under `pg_try_advisory_xact_lock` promotes due rows with `UPDATE ... WHERE status='Scheduled' AND execution_time <= now RETURNING`, and executes only the returned rows.
    - *Test:* a row cancelled between the read and the promotion is not executed.
22. With a database per tenant, the outbox row is written on the tenant session's connection, and the post-send delete is routed by tenant id to that database. Each tenant database has its own recovery agent and its own orphan sweep, fed live node numbers from the main database.
    - *Test:* killing a node recovers its rows in every tenant database.
23. The outbox makes **no** ordering promise (at-least-once, unordered). Ordering is provided only on the consuming side, by single-consumer exclusive listeners or GroupId-hashed single-consumer slots.
    - *Test:* a JVM port claiming per-destination ordering would need an ordering column and `ORDER BY` in recovery, which Wolverine does not have.

---

## Pending changes after 7.2

These are in `origin/main` or `7-3-integration` (`9df0866c4`) but **not** in the release described above:

- **GH-6779.** Recovery drains a backlog bounded by what the destination can hold. The inbox recovery page cap defaults to 1,000; `RestoreV6Defaults` leaves the relational inbox uncapped. Commits `92d838069`, `6c5f9ebe5`, `c4cace7e6`.
- **GH-6780 / GH-6783.** A set-based inbox recovery claim (`e92b93054`).
- **GH-6781.** A set-based batched mark-as-handled with the GH-5423 guard. PostgreSQL marks a batch in one statement (`6e1904487`, `94db73df9`).
- **GH-6823.** Stale inbox/outbox and node-record cutoffs are computed in SQL on the database's clock, not the app's (`2bb4044e3`).
- **GH-6853.** `PlayScheduledMessagesAsync` deletes the played row.
- **GH-6788 (docs).** Inbox recovery for a message database runs on its durability agent's node. This matches the code read in §4.

package net.jasperfx.marten.events

import net.jasperfx.events.StorageOperations
import net.jasperfx.marten.DocumentOperations
import net.jasperfx.marten.StoreOptions
import net.jasperfx.projections.EventProjectionBase
import net.jasperfx.projections.ValidatedProjection
import net.jasperfx.weasel.schema.SchemaObject

/**
 * What a projection reads and writes through (#50): the session whose save runs it, without the save. Marten hands a
 * projection the same thing, an `IDocumentOperations` that is also JasperFx's `IStorageOperations`.
 *
 * Everything queued here joins the unit of work that appends the events: the same composite, the same round trip and
 * the same commit. A read is a round trip of its own, and sees what is stored, not what the save has queued.
 *
 * Two calls are refused: appending events, which an inline projection cannot do (the save prepared its events
 * before its projections ran), and saving, which this type does not have. `close` does nothing: the session is its
 * opener's. [forTenant] writes another tenant's documents in the same unit of work.
 */
interface ProjectionOperations : DocumentOperations, StorageOperations {
    /** The document of [type] with [id], or null. One round trip, unless the session's identity map holds it. */
    override fun <T : Any> load(type: Class<T>, id: Any): T?

    override fun forTenant(tenantId: String): ProjectionOperations

    /** Nothing: the session belongs to whoever opened it. */
    override fun close()
}

/**
 * A projection that needs schema objects of its own: Marten's `IProjectionSchemaSource`. They are part of the event
 * store's schema, so the store creates and migrates them with it, whatever the projection's lifecycle.
 */
internal interface ProjectionSchemaSource {
    fun createSchemaObjects(): List<SchemaObject>
}

/**
 * A projection that is handed each event with the session to write with: Marten's `EventProjection`. Written one of
 * two ways (see [EventProjectionBase]):
 *
 * - override `apply(operations, event)` and switch over the event's data;
 * - register a handler per event class in the constructor: `project`, `projectEvent`, `create`, `createFromEvent`.
 *
 * ```java
 * class ImportProjection extends EventProjection {
 *     ImportProjection() {
 *         create(ImportFinished.class, ImportHistory.class, e -> new ImportHistory(e.activityId(), e.finished()));
 *         project(ImportFailed.class, (e, operations) -> operations.delete(ImportHistory.class, e.activityId()));
 *     }
 * }
 * ```
 *
 * The documents of `create` handlers are document types of the store as soon as the projection is registered. A
 * document an `apply` body or a `project` handler stores is found by nothing: name it with `registerPublishedType`
 * for its table to be migrated with the store and cleared by a rebuild, else it is mapped at its first use.
 *
 * Register it with `projections.add(projection, ProjectionLifecycle.INLINE)`. Its events are the ones of its handlers,
 * or of `@Handles` / `includeType`; an inline projection is handed every event of a save and passes over the others.
 */
abstract class EventProjection protected constructor() :
    EventProjectionBase<ProjectionOperations>(ProjectionOperations::class.java), ValidatedProjection<StoreOptions>, ProjectionSchemaSource {

    /**
     * Tables, functions or other objects this projection writes to, added in its constructor: Marten's
     * `SchemaObjects`. The store creates and migrates them with its event tables. The projection writes to them with
     * `operations.queueSqlCommand(...)`, which joins the save's unit of work.
     */
    val schemaObjects: MutableList<SchemaObject> = ArrayList()

    final override fun createSchemaObjects(): List<SchemaObject> = java.util.List.copyOf(schemaObjects)

    /** Marten's `storeEntity`: `operations.Store(entity)`. */
    override fun storeEntity(operations: ProjectionOperations, entity: Any) = operations.store(entity)

    override fun optionsType(): Class<StoreOptions> = StoreOptions::class.java

    /** Marten's `EventProjection.ValidateConfiguration`: the projection is assembled again. Override it to add rules. */
    override fun validateConfiguration(options: StoreOptions): List<String> {
        assembleAndAssertValidity()
        return emptyList()
    }
}

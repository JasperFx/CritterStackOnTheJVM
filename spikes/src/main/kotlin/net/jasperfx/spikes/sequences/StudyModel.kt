package net.jasperfx.spikes.sequences

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.weasel.StoreObserver
import java.util.UUID
import javax.sql.DataSource

data class ItemPicked(val sku: String, val quantity: Int)

/** A document with a title no other may have. */
class Parcel(var id: UUID = UUID.randomUUID(), var title: String = "")

data class SeatTag(val value: UUID)
data class BuyerTag(val value: UUID)

/** How many events a boundary holds. */
class SeatCount { var events = 0 }

class SeatCounts : SingleStreamProjection<SeatCount, UUID, ItemPicked>() {
    override fun evolve(snapshot: SeatCount?, id: UUID?, event: EventEnvelope<out ItemPicked>): SeatCount =
        (snapshot ?: SeatCount()).also { it.events++ }
}

/** The store of the sequence study: events with two tag types where [tagged], and one document type with a unique index. */
object StudyModel {
    fun options(
        dataSource: DataSource, schema: String, mode: EventAppendMode, tagged: Boolean = false, observer: StoreObserver = StoreObserver.NONE,
        configure: (StoreOptions.Builder) -> Unit = {},
    ): DocumentStore {
        val builder = StoreOptions.builder(dataSource).databaseSchemaName(schema).autoCreate(AutoCreate.ALL).observer(observer)
        builder.events { events ->
            events.appendMode(mode).addEventType(ItemPicked::class.java)
            if (tagged) {
                events.registerTagType(SeatTag::class.java, "seat")
                events.registerTagType(BuyerTag::class.java, "buyer")
            }
        }
        builder.document(Parcel::class.java) { it.uniqueIndex("title") }
        builder.projections { it.add(EveryPicks(), ProjectionLifecycle.LIVE) }
        if (tagged) builder.projections { it.add(SeatCounts(), ProjectionLifecycle.LIVE) }
        configure(builder)
        return builder.buildStore()
    }

    fun seat(id: SeatTag): EventTagQuery = EventTagQuery.forTag(id)
}

/** An aggregate of one stream, folded live. */
class EveryPick { var id: UUID? = null; var events = 0 }

class EveryPicks : SingleStreamProjection<EveryPick, UUID, ItemPicked>() {
    override fun evolve(snapshot: EveryPick?, id: UUID?, event: EventEnvelope<out ItemPicked>): EveryPick =
        (snapshot ?: EveryPick()).also { it.events++ }
}

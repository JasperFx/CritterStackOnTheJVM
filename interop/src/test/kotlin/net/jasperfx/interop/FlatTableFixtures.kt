package net.jasperfx.interop

import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.ConfiguresFlatTable
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.flattened.FlatTableProjection
import net.jasperfx.projections.flattened.SchemaNameSource
import net.jasperfx.weasel.tables.Table
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.UUID

// The JVM twins of FlatTableFixtures.cs (#50), under the same simple names.

/** The constants carry the .NET names, as an enum shared with a .NET store under its names must. */
enum class FlatState { Open, OnHold, Closed }

data class FlatCode(val value: Int)

data class FlatPlace(val city: String?, val floor: Int)

data class FlatOpened(
    val account: String, val count: Int, val total: Long, val amount: BigDecimal, val ratio: Double, val flag: Boolean,
    val state: FlatState, val before: FlatState?, val openedOn: LocalDateTime, val seenAt: OffsetDateTime, val day: LocalDate,
    val code: FlatCode, val place: FlatPlace?, val note: String?,
)

data class FlatAdded(val account: String, val count: Int, val amount: BigDecimal)
data class FlatTaken(val account: String, val count: Int, val amount: BigDecimal)
data class FlatNoted(val account: String, val note: String?)
data class FlatClosed(val account: String)

/** A row per stream, with a column for each kind of value. The column types are the store's own: nothing declares them. */
class FlatLedger(key: Class<*>) : FlatTableProjection("flat_ledger", SchemaNameSource.EVENT_SCHEMA), ConfiguresFlatTable {
    init {
        table().addColumn("id", key).asPrimaryKey()
        project(FlatOpened::class.java) { map ->
            listOf("account", "count", "total", "amount", "ratio", "flag", "state", "before", "openedOn", "seenAt", "day", "code", "place.city").forEach { map.map(it) }
            map.map("place.floor", "level").notNull()
            map.map("note", "remark")
            map.setValue("status", "opened")
            map.setValue("revision", 1)
        }
        project(FlatAdded::class.java) { map ->
            map.incrementBy("count")
            map.incrementBy("amount")
            map.increment("revision")
            map.setValue("status", "added to")
        }
        project(FlatTaken::class.java) { map ->
            map.decrementBy("count")
            map.decrementBy("amount")
            map.decrement("revision")
        }
        project(FlatNoted::class.java) { map -> map.map("note", "remark") }
        delete(FlatClosed::class.java)
    }

    override fun configureTable(table: Table) { table.modifyColumn("level").defaultValue(0) }
}

/** A row per account, whatever the stream, with an index of the application's own. */
class FlatAccounts : FlatTableProjection("flat_accounts", SchemaNameSource.DOCUMENT_SCHEMA), ConfiguresFlatTable {
    init {
        table().addColumn("account", String::class.java).asPrimaryKey()
        project(FlatOpened::class.java, { map ->
            map.map("count")
            map.map("amount")
            map.setValue("changes", 0)
            map.setValue("last", "opened")
        }, "account")
        project(FlatAdded::class.java, { map ->
            map.incrementBy("count")
            map.incrementBy("amount")
            map.increment("changes")
            map.setValue("last", "added")
        }, "account")
        project(FlatTaken::class.java, { map ->
            map.decrementBy("count")
            map.decrementBy("amount")
            map.decrement("changes")
            map.setValue("last", "taken")
        }, "account")
        delete(FlatClosed::class.java, "account")
    }

    override fun configureTable(table: Table) { table.addIndex("ix_flat_accounts_last", "last") }
}

object FlatTableShapes {
    const val GUIDS = "flat-tables"
    const val KEYS = "flat-tables-string"
    const val ENUM_NAMES = "flat-tables-enum-names"

    /** Two shapes of the console only: two event types of one simple name, and a table with upper-case letters in its name. */
    const val SAME_NAMES = "flat-tables-same-names"
    const val MIXED_CASE = "flat-tables-mixed-case"

    val names: List<String> = listOf(GUIDS, KEYS, ENUM_NAMES)

    fun keyed(shape: String): Boolean = shape == KEYS

    fun configure(shape: String, options: StoreOptions.Builder) {
        if (keyed(shape)) options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        if (shape == ENUM_NAMES) options.duplicatedFieldEnumStorage(EnumStorage.AS_STRING)
        options.projections {
            it.add(FlatLedger(if (keyed(shape)) String::class.java else UUID::class.java), ProjectionLifecycle.INLINE)
            it.add(FlatAccounts(), ProjectionLifecycle.INLINE)
        }
    }
}

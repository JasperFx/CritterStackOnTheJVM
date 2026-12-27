package net.jasperfx.marten.events.schema

import net.jasperfx.events.StorageConstants
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.events.tags.TagValueCodec
import net.jasperfx.marten.EventStoreOptions
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.Sequence
import net.jasperfx.weasel.schema.PostgresqlIdentifier
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table
import java.time.LocalDate
import java.util.UUID

/**
 * The schema objects of the event tags (#51): Marten 10.7.0's `DcbStorageMode.TagTables`, its default. One table per
 * tag type in the order the types were registered, then the versions a boundary is checked by and the sequence every
 * version comes from. A store with no tag type has none of them.
 */
internal object EventTagTables {
    const val VERSIONS: String = "mt_dcb_tag_version"
    const val VERSION_SEQUENCE: String = "mt_dcb_tag_version_sequence"

    /** Marten's `DcbTagVersionTable.SequenceStart`: above any counter a row written before marten#6035 can hold. */
    private const val SEQUENCE_START = 1_000_000_000_000_000L

    fun tableName(schema: Identifier, tag: TagTypeRegistration): DbObjectName =
        DbObjectName(schema, Identifier.of("mt_event_tag_" + tag.tableSuffix()))

    /** The parameter of `mt_quick_append_events` that carries the first tag of this type of each event. */
    fun parameterName(tag: TagTypeRegistration): Identifier = Identifier.of("tag_" + tag.tableSuffix() + "_values")

    /** Marten's `EventTagTable.PostgresqlTypeFor`: the column a tag's value is kept in. */
    fun columnType(tag: TagTypeRegistration): String = when (tag.simpleType()) {
        String::class.java -> "text"
        UUID::class.java -> "uuid"
        Int::class.javaObjectType -> "integer"
        Long::class.javaObjectType -> "bigint"
        Short::class.javaObjectType -> "smallint"
        LocalDate::class.java -> "date"
        else -> throw IllegalArgumentException(unsupported(tag))
    }

    fun unsupported(tag: TagTypeRegistration): String =
        "Unsupported tag value type '${tag.simpleType().simpleName}' for tag type '${tag.tagType().name}'. Supported types: " +
            "${TagValueCodec.supportedTypeNames()}. A tag table keeps the tag's inner value in a column of that type, so wrap one of them instead."

    fun schemaObjects(schema: Identifier, events: EventStoreOptions, tagTypes: List<TagTypeRegistration>): List<SchemaObject> =
        if (tagTypes.isEmpty()) emptyList()
        else tagTypes.map { tagTable(schema, events, it) } + versions(schema) + Sequence(EventTables.name(schema, VERSION_SEQUENCE), SEQUENCE_START)

    /** Marten's `EventTagTable`: the value leads the key, and the index answers for the foreign key of a deleted event. */
    private fun tagTable(schema: Identifier, events: EventStoreOptions, tag: TagTypeRegistration): Table {
        val name = tableName(schema, tag)
        val table = Table(name)
        table.addColumn("value", columnType(tag)).notNull().asPrimaryKey()
        if (events.tenancyStyle == TenancyStyle.CONJOINED) {
            table.addColumn("tenant_id", "varchar").defaultValueByString(StorageConstants.DEFAULT_TENANT_ID).asPrimaryKey()
        }
        table.addColumn("seq_id", "bigint").notNull().asPrimaryKey().foreignKeyTo(EventTables.name(schema, EventTables.EVENTS), "seq_id")
        table.primaryKeyName = PostgresqlIdentifier.shorten("pk_" + name.name.value)
        table.indexes.add(IndexDefinition(PostgresqlIdentifier.shorten("idx_" + name.name.value + "_seq_id")).also { it.columns = listOf("seq_id") })
        return table
    }

    /** Marten's `DcbTagVersionTable`. `version` has no index, so that an update of it can stay in its page. */
    private fun versions(schema: Identifier): Table {
        val table = Table(EventTables.name(schema, VERSIONS))
        table.addColumn("tag_table", "varchar").notNull().asPrimaryKey()
        table.addColumn("tag_value", "text").notNull().asPrimaryKey()
        table.addColumn("tenant_id", "varchar").defaultValueByString(StorageConstants.DEFAULT_TENANT_ID).notNull().asPrimaryKey()
        table.addColumn("version", "bigint").defaultValueByExpression("0").notNull()
        table.primaryKeyName = "pk_$VERSIONS"
        return table
    }
}

package net.jasperfx.marten.sessions

import net.jasperfx.marten.AdvancedSql
import net.jasperfx.marten.Row2
import net.jasperfx.marten.Row3
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.weasel.CallerSql
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.CompositeText
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.ScalarReader
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.ZoneOffset
import java.util.Spliterator
import java.util.Spliterators
import java.util.UUID
import java.util.stream.Stream
import java.util.stream.StreamSupport

/** Binds one value an application handed over beside its SQL (#33, #41). A null has no type: the server infers one. */
internal fun bindCallerValue(builder: CommandBuilder, value: Any?) {
    when (value) {
        null -> builder.bindNull(Types.NULL)
        is String -> builder.bindString(value)
        is Int -> builder.bindInt(value)
        is Long -> builder.bindLong(value)
        is Boolean -> builder.bindBoolean(value)
        is UUID -> builder.bindUuid(value)
        is Instant -> builder.bindObject(value.atOffset(ZoneOffset.UTC)) // the driver takes no Instant
        else -> builder.bindObject(value)
    }
}

/**
 * A statement the application wrote, with the values it binds: by position, or by name. The count of positional
 * values is checked here, before anything is sent (Marten's "Wrong number of supplied parameters").
 */
internal class BoundSql private constructor(val sql: CallerSql, private val positional: Array<out Any?>?, private val named: Map<String, *>?) {
    /** The caller's text. */
    val text: String get() = sql.text

    fun appendTo(builder: CommandBuilder) {
        builder.appendTemplate(sql.text) // sql-gate: the application's own statement, as written in its code; every value is bound below
        if (positional != null) {
            for (value in positional) bindCallerValue(builder, value)
        } else {
            for (i in 0 until sql.parameterCount) bindCallerValue(builder, named!![sql.nameAt(i)])
        }
    }

    companion object {
        fun of(sql: String, values: Array<out Any?>): BoundSql = positional(CallerSql.positional(sql.trim()), values)

        fun of(placeholder: Char, sql: String, values: Array<out Any?>): BoundSql =
            positional(if (placeholder == '?') CallerSql.positional(sql.trim()) else CallerSql.positional(sql.trim(), placeholder), values)

        fun of(sql: String, values: Map<String, *>): BoundSql = BoundSql(CallerSql.named(sql.trim(), values.keys), null, values)

        private fun positional(sql: CallerSql, values: Array<out Any?>): BoundSql {
            sql.requireValues(values.size)
            return BoundSql(sql, values, null)
        }
    }
}

/**
 * Marten's rule for a query by SQL (`UserSuppliedQueryHandler`): a whole select is sent as written, anything else
 * is a fragment that goes behind the document type's own select. Two departures, both the owner's to overrule (#41):
 * `with` counts only as the statement's first word (Marten finds it anywhere, in a literal too), and a fragment
 * always gets a space in front (Marten glues one that holds ` where ` but starts with neither `where` nor `order`).
 */
internal object SqlShape {
    /** True when [sql], trimmed, starts with `select`, or with `with` and has a `select` outside parentheses. */
    fun isWholeSelect(sql: String): Boolean {
        if (sql.startsWith("select", ignoreCase = true)) return true
        if (!sql.startsWith("with", ignoreCase = true) || (sql.length > 4 && (sql[4].isLetterOrDigit() || sql[4] == '_'))) return false
        var depth = 0
        for (i in 4 until sql.length) {
            val c = sql[i]
            if (c == '(') depth++ else if (c == ')') depth--
            if (depth == 0 && sql.regionMatches(i, "select", 0, 6, ignoreCase = true)) return true
        }
        return false
    }

    /** True when the fragment [sql] already carries its `where`, or needs none: Marten's test, word for word. */
    fun bringsItsOwnWhere(sql: String): Boolean =
        sql.startsWith("where", ignoreCase = true) || sql.startsWith("order", ignoreCase = true) || sql.contains(" where ", ignoreCase = true)
}

/** How one value of a row is read: as the result's columns, or as the fields of one `row(…)` value. */
internal abstract class Element<T : Any> {
    /** From the columns of the row [rs] is on, starting at [first] (1-based). */
    abstract fun fromColumns(rs: ResultSet, first: Int): T?

    /** From the fields of a `row(…)` value. */
    abstract fun fromFields(fields: List<String?>): T?

    /** From the `row(…)` value in [column]; null when the value itself is null. */
    fun fromRow(rs: ResultSet, column: Int): T? {
        val text = rs.getString(column) ?: return null
        return fromFields(CompositeText.fields(text))
    }
}

internal class ScalarElement<T : Any>(private val reader: ScalarReader<T>) : Element<T>() {
    override fun fromColumns(rs: ResultSet, first: Int): T? = reader.read(rs, first)
    override fun fromFields(fields: List<String?>): T? = fields[0]?.let(reader::parse)
}

internal class JsonElement<T : Any>(private val type: Class<T>, private val serializer: StoreSerializer) : Element<T>() {
    override fun fromColumns(rs: ResultSet, first: Int): T? = rs.getString(first)?.let { serializer.fromJson(it, type) }
    override fun fromFields(fields: List<String?>): T? = fields[0]?.let { serializer.fromJson(it, type) }
}

/**
 * A document read by its storage and entered into the session as a loaded one is: the identity map answers with the
 * document it already holds for the id, the version is tracked, and the listeners hear of a document that is new
 * to the session.
 */
internal class DocumentElement<T : Any>(
    private val type: Class<T>,
    private val storage: DocumentStorage<T>,
    private val session: SessionImpl,
) : Element<T>() {
    private var seen: ResultSet? = null
    private var withId = true

    /** The first row of a result decides, from the first column's type, whether the columns start with the id. */
    override fun fromColumns(rs: ResultSet, first: Int): T? {
        if (seen !== rs) {
            withId = storage.hasIdColumn(rs, first)
            seen = rs
        }
        return entered(storage.readColumns(rs, first, withId, session))
    }

    override fun fromFields(fields: List<String?>): T? = entered(storage.readFields(fields, session))

    /** From a row of the storage's own select: what a where-fragment reads. */
    fun fromSelected(rs: ResultSet): T? = entered(storage.readSelected(rs, session))

    private fun entered(document: T): T? {
        val tracked = session.trackedDocumentsFor(type)
        val core = session.core
        if (tracked == null) {
            if (core.listeners.isNotEmpty()) core.documentLoaded(storage.identity(document), document)
            return document
        }
        val id = storage.identity(document)
        val existing = tracked.putIfAbsent(id, document)
        if (existing == null) {
            if (core.listeners.isNotEmpty()) core.documentLoaded(id, document)
            return document
        }
        if (type.isInstance(existing)) return type.cast(existing)
        throw ClassCastException(
            "The SQL returned the ${type.name} with the id $id, and this session already holds a ${existing.javaClass.name} with that id")
    }
}

/** One statement of the application's, every row read by [row]. With [select], a fragment behind that select. */
internal class SqlListHandler<R>(private val select: String?, private val sql: BoundSql, private val row: (ResultSet) -> R) : QueryHandler<List<R>> {
    override fun configureCommand(builder: CommandBuilder) {
        if (select != null) {
            builder.appendTemplate(select) // sql-gate: the storage's own select, written once by SqlText from the mapping's table name and literals
            if (SqlShape.bringsItsOwnWhere(sql.text)) builder.append(" ") else builder.append(" where ")
        }
        sql.appendTo(builder)
    }

    override fun handle(rs: ResultSet, index: Int): List<R> {
        val rows = ArrayList<R>()
        while (rs.next()) rows.add(row(rs))
        return rows
    }
}

/** `select nextval(…)`: Marten's `NextSequenceValue`, the sequence's name bound and resolved by the server. */
internal class NextSequenceValue(private val name: String, private val asInt: Boolean) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select nextval(").appendParameter(name)
        if (asInt) builder.append("::regclass)::int") else builder.append("::regclass)")
    }

    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}

/** [AdvancedSql] over one session. */
internal class AdvancedSqlImpl(private val session: SessionImpl) : AdvancedSql {
    /** How a [type] is read: Marten's `GetSelectClause`, with the mapping deciding what a document is. */
    private fun <T : Any> element(type: Class<T>): Element<T> {
        ScalarReader.of(type)?.let { return ScalarElement(it) }
        val storage = session.core.store.documents.storageIfDocument(type)
        return if (storage == null) JsonElement(type, session.serializer) else DocumentElement(type, storage, session)
    }

    private fun <T : Any> one(type: Class<T>): (ResultSet) -> T? {
        val element = element(type)
        return { rs -> element.fromColumns(rs, 1) }
    }

    private fun <A : Any, B : Any> two(first: Class<A>, second: Class<B>): (ResultSet) -> Row2<A, B> {
        val a = element(first)
        val b = element(second)
        return { rs -> Row2(a.fromRow(rs, 1), b.fromRow(rs, 2)) }
    }

    private fun <A : Any, B : Any, C : Any> three(first: Class<A>, second: Class<B>, third: Class<C>): (ResultSet) -> Row3<A, B, C> {
        val a = element(first)
        val b = element(second)
        val c = element(third)
        return { rs -> Row3(a.fromRow(rs, 1), b.fromRow(rs, 2), c.fromRow(rs, 3)) }
    }

    private fun <R> list(sql: BoundSql, row: (ResultSet) -> R): List<R> = session.read(SqlListHandler(null, sql, row)) ?: emptyList()

    override fun <T : Any> query(type: Class<T>, sql: String, vararg parameters: Any?): List<T?> = list(BoundSql.of(sql, parameters), one(type))
    override fun <T : Any> query(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): List<T?> =
        list(BoundSql.of(placeholder, sql, parameters), one(type))
    override fun <T : Any> query(type: Class<T>, sql: String, parameters: Map<String, *>): List<T?> = list(BoundSql.of(sql, parameters), one(type))

    override fun <A : Any, B : Any> query(first: Class<A>, second: Class<B>, sql: String, vararg parameters: Any?): List<Row2<A, B>> =
        list(BoundSql.of(sql, parameters), two(first, second))
    override fun <A : Any, B : Any> query(first: Class<A>, second: Class<B>, placeholder: Char, sql: String, vararg parameters: Any?): List<Row2<A, B>> =
        list(BoundSql.of(placeholder, sql, parameters), two(first, second))
    override fun <A : Any, B : Any> query(first: Class<A>, second: Class<B>, sql: String, parameters: Map<String, *>): List<Row2<A, B>> =
        list(BoundSql.of(sql, parameters), two(first, second))

    override fun <A : Any, B : Any, C : Any> query(first: Class<A>, second: Class<B>, third: Class<C>, sql: String, vararg parameters: Any?): List<Row3<A, B, C>> =
        list(BoundSql.of(sql, parameters), three(first, second, third))
    override fun <A : Any, B : Any, C : Any> query(
        first: Class<A>, second: Class<B>, third: Class<C>, placeholder: Char, sql: String, vararg parameters: Any?,
    ): List<Row3<A, B, C>> = list(BoundSql.of(placeholder, sql, parameters), three(first, second, third))
    override fun <A : Any, B : Any, C : Any> query(
        first: Class<A>, second: Class<B>, third: Class<C>, sql: String, parameters: Map<String, *>,
    ): List<Row3<A, B, C>> = list(BoundSql.of(sql, parameters), three(first, second, third))

    override fun <T : Any> stream(type: Class<T>, sql: String, vararg parameters: Any?): Stream<T?> = session.stream(BoundSql.of(sql, parameters), one(type))
    override fun <T : Any> stream(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): Stream<T?> =
        session.stream(BoundSql.of(placeholder, sql, parameters), one(type))
    override fun <T : Any> stream(type: Class<T>, sql: String, parameters: Map<String, *>): Stream<T?> =
        session.stream(BoundSql.of(sql, parameters), one(type))

    override fun <A : Any, B : Any> stream(first: Class<A>, second: Class<B>, sql: String, vararg parameters: Any?): Stream<Row2<A, B>> =
        session.stream(BoundSql.of(sql, parameters), two(first, second))
    override fun <A : Any, B : Any> stream(first: Class<A>, second: Class<B>, placeholder: Char, sql: String, vararg parameters: Any?): Stream<Row2<A, B>> =
        session.stream(BoundSql.of(placeholder, sql, parameters), two(first, second))
    override fun <A : Any, B : Any> stream(first: Class<A>, second: Class<B>, sql: String, parameters: Map<String, *>): Stream<Row2<A, B>> =
        session.stream(BoundSql.of(sql, parameters), two(first, second))

    override fun <A : Any, B : Any, C : Any> stream(first: Class<A>, second: Class<B>, third: Class<C>, sql: String, vararg parameters: Any?): Stream<Row3<A, B, C>> =
        session.stream(BoundSql.of(sql, parameters), three(first, second, third))
    override fun <A : Any, B : Any, C : Any> stream(
        first: Class<A>, second: Class<B>, third: Class<C>, placeholder: Char, sql: String, vararg parameters: Any?,
    ): Stream<Row3<A, B, C>> = session.stream(BoundSql.of(placeholder, sql, parameters), three(first, second, third))
    override fun <A : Any, B : Any, C : Any> stream(
        first: Class<A>, second: Class<B>, third: Class<C>, sql: String, parameters: Map<String, *>,
    ): Stream<Row3<A, B, C>> = session.stream(BoundSql.of(sql, parameters), three(first, second, third))
}

/**
 * The rows of an open cursor as a stream. Reading the last row closes the cursor, and so does closing the stream or
 * the session; a failure while reading closes it too.
 */
internal fun <R> streamOf(cursor: SessionCursor, row: (ResultSet) -> R): Stream<R> {
    val rows = cursor.rows
    val iterator = object : Iterator<R> {
        private var state = 0 // 0 unknown, 1 on a row, 2 done

        override fun hasNext(): Boolean {
            if (state == 0) {
                val more = try {
                    !cursor.isClosed && rows.next()
                } catch (e: Throwable) {
                    try { cursor.close() } catch (c: Throwable) { e.addSuppressed(c) }
                    throw e
                }
                if (more) state = 1 else { state = 2; cursor.close() }
            }
            return state == 1
        }

        override fun next(): R {
            if (!hasNext()) throw NoSuchElementException()
            state = 0
            try {
                return row(rows)
            } catch (e: Throwable) {
                try { cursor.close() } catch (c: Throwable) { e.addSuppressed(c) }
                throw e
            }
        }
    }
    return StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, Spliterator.ORDERED), false).onClose(cursor::close)
}

/** The quoted, schema-qualified form of [name], as the server's name resolution takes it. */
internal fun regclassText(name: DbObjectName): String = name.sql

package net.jasperfx.marten

import java.util.stream.Stream

/**
 * Two values read from one row of an [AdvancedSql] query: what Marten returns as a tuple. Either is null when its
 * `row(…)` value is null, as for the right-hand side of a left join with no match.
 *
 * The name is provisional (#41).
 */
data class Row2<A : Any, B : Any>(val first: A?, val second: B?)

/** Three values read from one row of an [AdvancedSql] query. See [Row2]. The name is provisional (#41). */
data class Row3<A : Any, B : Any, C : Any>(val first: A?, val second: B?, val third: C?)

/**
 * Marten's `IAdvancedSql` (#41, `docs/marten/RAW_SQL.md`): a whole statement the application wrote, read into
 * scalars, shapes deserialized from JSON, documents, or rows of two or three of them. From
 * [QuerySession.advancedSql].
 *
 * **What a type is read as.** A scalar (`String`, `Integer`, `Long`, `Short`, `Boolean`, `Double`, `Float`,
 * `BigDecimal`, `UUID`, `Instant`, `OffsetDateTime`, `LocalDate`, `LocalDateTime`, `byte[]`, `InetAddress`) is read
 * as it is. A document type (one the store maps, or a class with an id member) is read by its storage, through
 * the session's identity map and version tracking, from the columns Marten's selector reads, in this order: `id`,
 * `data`, then `mt_doc_type` for a hierarchy, `mt_version` for a versioned type, and the metadata columns that have
 * a member. The `id` may be left out, as Marten reads a document on a query session: with plain columns a first
 * column of `json` or `jsonb` is the data, and in a `row(…)` value one field fewer means there is no id. Either
 * list is read on every kind of session, and the id comes from the document itself. Any other class is
 * deserialized from JSON by the store's serializer.
 *
 * **One type** reads the result's columns from the first one. **Two or three types** read one `row(…)` value
 * each, exactly as Marten's SQL is written:
 *
 * ```sql
 * select row(a.id, a.data, a.mt_version), row(b.id, b.data, b.mt_version), row(count(*) over())
 * from orders a left join order_details b on a.id = b.id
 * ```
 *
 * **Parameters** are bound, never part of the text: `?` in order (a `?` inside a literal or a comment is not one,
 * and `??` is a literal question mark), another placeholder character where the SQL uses `?` itself, or `:name`
 * with a map. The number of values is checked before anything is sent.
 *
 * Nothing is added to the SQL: no tenant, soft-delete or sub-class filter. A SQL null is a null element.
 */
interface AdvancedSql {
    /** Every row of [sql] as a [type]. */
    fun <T : Any> query(type: Class<T>, sql: String, vararg parameters: Any?): List<T?>

    /** [query] with [placeholder] where a value goes, for SQL that uses `?` itself. */
    fun <T : Any> query(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): List<T?>

    /** [query] with `:name` where the value of that key of [parameters] goes. Names are matched exactly. */
    fun <T : Any> query(type: Class<T>, sql: String, parameters: Map<String, *>): List<T?>

    /** Every row of [sql] as two values, each from one `row(…)`. */
    fun <A : Any, B : Any> query(first: Class<A>, second: Class<B>, sql: String, vararg parameters: Any?): List<Row2<A, B>>

    /** The two-value [query] with [placeholder] where a value goes. */
    fun <A : Any, B : Any> query(first: Class<A>, second: Class<B>, placeholder: Char, sql: String, vararg parameters: Any?): List<Row2<A, B>>

    /** The two-value [query] with named parameters. */
    fun <A : Any, B : Any> query(first: Class<A>, second: Class<B>, sql: String, parameters: Map<String, *>): List<Row2<A, B>>

    /** Every row of [sql] as three values, each from one `row(…)`. */
    fun <A : Any, B : Any, C : Any> query(first: Class<A>, second: Class<B>, third: Class<C>, sql: String, vararg parameters: Any?): List<Row3<A, B, C>>

    /** The three-value [query] with [placeholder] where a value goes. */
    fun <A : Any, B : Any, C : Any> query(
        first: Class<A>, second: Class<B>, third: Class<C>, placeholder: Char, sql: String, vararg parameters: Any?,
    ): List<Row3<A, B, C>>

    /** The three-value [query] with named parameters. */
    fun <A : Any, B : Any, C : Any> query(
        first: Class<A>, second: Class<B>, third: Class<C>, sql: String, parameters: Map<String, *>,
    ): List<Row3<A, B, C>>

    /**
     * The rows of [sql] one at a time: Marten's `StreamAsync`. The rows are read from a server cursor in pages, so
     * the result is never in memory whole.
     *
     * **Close the stream** (try-with-resources, `use`): until it is closed, or read to its end, it holds a
     * connection and an open transaction on it. Closing the session closes every stream it still has open. At
     * repeatable read or serializable the stream reads in the session's transaction and ends with it.
     */
    fun <T : Any> stream(type: Class<T>, sql: String, vararg parameters: Any?): Stream<T?>

    /** [stream] with [placeholder] where a value goes. */
    fun <T : Any> stream(type: Class<T>, placeholder: Char, sql: String, vararg parameters: Any?): Stream<T?>

    /** [stream] with named parameters. */
    fun <T : Any> stream(type: Class<T>, sql: String, parameters: Map<String, *>): Stream<T?>

    /** The rows of [sql] one at a time, as two values each. See [stream]. */
    fun <A : Any, B : Any> stream(first: Class<A>, second: Class<B>, sql: String, vararg parameters: Any?): Stream<Row2<A, B>>

    /** The two-value [stream] with [placeholder] where a value goes. */
    fun <A : Any, B : Any> stream(first: Class<A>, second: Class<B>, placeholder: Char, sql: String, vararg parameters: Any?): Stream<Row2<A, B>>

    /** The two-value [stream] with named parameters. */
    fun <A : Any, B : Any> stream(first: Class<A>, second: Class<B>, sql: String, parameters: Map<String, *>): Stream<Row2<A, B>>

    /** The rows of [sql] one at a time, as three values each. See [stream]. */
    fun <A : Any, B : Any, C : Any> stream(first: Class<A>, second: Class<B>, third: Class<C>, sql: String, vararg parameters: Any?): Stream<Row3<A, B, C>>

    /** The three-value [stream] with [placeholder] where a value goes. */
    fun <A : Any, B : Any, C : Any> stream(
        first: Class<A>, second: Class<B>, third: Class<C>, placeholder: Char, sql: String, vararg parameters: Any?,
    ): Stream<Row3<A, B, C>>

    /** The three-value [stream] with named parameters. */
    fun <A : Any, B : Any, C : Any> stream(
        first: Class<A>, second: Class<B>, third: Class<C>, sql: String, parameters: Map<String, *>,
    ): Stream<Row3<A, B, C>>
}

/** [AdvancedSql.query] with the type from the call site, for a result that holds no SQL null. */
inline fun <reified T : Any> AdvancedSql.query(sql: String, vararg parameters: Any?): List<T> =
    query(T::class.java, sql, *parameters).requireNoNulls()

/** [AdvancedSql.stream] with the type from the call site. */
inline fun <reified T : Any> AdvancedSql.stream(sql: String, vararg parameters: Any?): Stream<T?> = stream(T::class.java, sql, *parameters)

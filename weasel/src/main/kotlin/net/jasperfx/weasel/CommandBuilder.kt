package net.jasperfx.weasel

import java.sql.PreparedStatement
import java.sql.Types
import java.util.UUID

/**
 * The JVM counterpart of Weasel's `ICommandBuilder` / `BatchBuilder`, targeting ONE pgJDBC `PreparedStatement`
 * that holds a `;`-separated composite (jvm_options §1(a)).
 *
 * - Placeholders are JDBC `?`, numbered 1..N across the whole composite. pgJDBC renumbers them `$1..$k` per
 *   sub-statement on the wire, so statement 1 of the baseline ("N restarts at 1 per statement") holds on the wire,
 *   and [parameterCount] reports the per-statement count Weasel's `ParameterCount` does.
 * - A literal `?` operator (jsonb `?`, `?|`, `?&`) must be written `??` through [appendQuestionMarkOperator].
 * - Pending parameters live in parallel arrays: a type tag, a `long` slot and a reference slot. No `List<Any>`, no
 *   boxing, no varargs. [bind] calls the typed setters.
 * - The builder is reused: [reset] keeps every array's capacity and the StringBuilder's.
 *
 * Not thread-safe; one per unit of work page.
 */
class CommandBuilder(initialParameters: Int = 32, initialSql: Int = 512) {
    private val sql = StringBuilder(initialSql)
    private var types = ByteArray(initialParameters)
    private var longs = LongArray(initialParameters)
    private var refs = arrayOfNulls<Any>(initialParameters)

    /** Total `?` in the composite, the number pgJDBC checks against 65,535. */
    var totalParameterCount = 0
        private set

    /** Parameters in the current statement only; resets at [startNewCommand] (Weasel `ParameterCount`). */
    var parameterCount = 0
        private set

    /** Statements opened so far. A statement opens on the first append after [startNewCommand]. */
    var statementCount = 0
        private set

    private var statementOpen = false

    /**
     * Shape hash, maintained as text is appended: O(appends), not O(chars), because a String's hashCode is cached in
     * the String and templates are constants. The cache verifies a hit with String.contentEquals, which compares the
     * builder's backing array with a vectorised mismatch.
     */
    var shapeHash = 0L
        private set

    private fun mix(v: Long) { var h = (shapeHash xor v) * -0x61c8864680b583ebL; h = h xor (h ushr 29); shapeHash = h }
    private fun mixString(s: String) = mix((s.hashCode().toLong() shl 32) or s.length.toLong())

    /** Rough request size: SQL chars plus parameter payload bytes, for the page byte cap. */
    var estimatedBytes = 0L
        private set

    val sqlLength: Int get() = sql.length

    // ---- SQL text ----

    /**
     * SQL text written in this codebase. Never a runtime value: values go in through the typed [appendParameter]
     * overloads, names through [appendIdentifier], and a literal that cannot be a parameter through
     * [appendEscapedLiteral] (issue #1). The build's `sqlInjectionGate` refuses a template or a variable here.
     */
    fun append(text: String): CommandBuilder {
        open()
        sql.append(text); mixString(text)
        return this
    }

    /** A name, quoted like `quote_ident`. */
    fun appendIdentifier(identifier: Identifier): CommandBuilder = append(identifier.sql)

    /** A schema-qualified name, each part quoted like `quote_ident`. */
    fun appendIdentifier(name: DbObjectName): CommandBuilder = append(name.sql)

    /**
     * The one escape hatch for a value that cannot be a bound parameter (for example plan-time partition pruning):
     * a text literal escaped like `quote_literal`. Prefer [appendParameter] everywhere else.
     */
    fun appendEscapedLiteral(value: String): CommandBuilder = append(SqlLiterals.quoteLiteral(value))

    fun append(c: Char): CommandBuilder {
        open()
        sql.append(c); mix(c.code.toLong())
        return this
    }

    fun append(value: Int): CommandBuilder {
        open(); sql.append(value); mix(0x100000000L + value); return this
    }

    private fun placeholder(text: String) { sql.append(text); mixString(text) }
    private fun placeholder() { sql.append('?'); mix('?'.code.toLong()) }

    /** jsonb's `?` operator. pgJDBC treats `??` as a literal `?` (Parser.java:129-131). */
    fun appendQuestionMarkOperator(): CommandBuilder = append("??")

    /**
     * Weasel's `AppendWithParameters(text, '?')` for cached SQL: the text already carries `?` placeholders, and the
     * caller binds them in order with the typed `bind*` overloads below. No split, no array.
     * Opens the statement first, so parameterless text is never dropped (weasel#526).
     */
    fun appendTemplate(template: String): CommandBuilder {
        open()
        sql.append(template); mixString(template)
        return this
    }

    /**
     * Close the current statement. The next append opens a new one. Two calls in a row do not produce an empty
     * statement, and text appended before any parameter is kept (weasel#526).
     */
    fun startNewCommand() {
        if (statementOpen) {
            sql.append(';'); mix(';'.code.toLong())
            statementOpen = false
            parameterCount = 0
        }
    }

    private fun open() {
        if (!statementOpen) {
            statementOpen = true
            statementCount++
            parameterCount = 0
        }
    }

    // ---- parameters: each writes '?' and records the value ----

    fun appendParameter(value: Long): CommandBuilder { bindLong(value); placeholder(); return this }
    fun appendParameter(value: Int): CommandBuilder { bindInt(value); placeholder(); return this }
    fun appendParameter(value: Boolean): CommandBuilder { bindBoolean(value); placeholder(); return this }
    fun appendParameter(value: UUID?): CommandBuilder { bindUuid(value); placeholder(); return this }
    fun appendParameter(value: String?): CommandBuilder { bindString(value); placeholder(); return this }

    /** jsonb from a String: `?::jsonb`, bound with setString (pgJDBC sends it as text, the server casts). */
    fun appendJsonb(json: String?): CommandBuilder { bindString(json); placeholder(JSONB); return this }

    /** A pooled array, bound with exactly its `count` elements. jsonb[] goes as text[] plus `::jsonb[]`. */
    fun appendParameter(array: PooledArray): CommandBuilder { bindObject(array); placeholder(); return this }
    fun appendJsonbArray(array: PooledStringArray): CommandBuilder { bindObject(array); placeholder(JSONB_ARRAY); return this }

    /** An exact-size `long[]`; pgJDBC binary-encodes it (ArrayEncoding). */
    fun appendParameter(values: LongArray): CommandBuilder { bindObject(values); placeholder(); return this }

    /** An exact-size `String[]` as `text[]`. */
    fun appendParameter(values: Array<String?>): CommandBuilder { bindObject(values); placeholder(); return this }

    // ---- bind without writing a placeholder, for appendTemplate ----

    fun bindLong(v: Long) = add(T_LONG, v, null, 8)
    fun bindInt(v: Int) = add(T_INT, v.toLong(), null, 4)
    fun bindBoolean(v: Boolean) = add(T_BOOL, if (v) 1 else 0, null, 1)
    fun bindUuid(v: UUID?) = if (v == null) add(T_NULL, Types.OTHER.toLong(), null, 0) else add(T_UUID, 0, v, 16)
    fun bindString(v: String?) = if (v == null) add(T_NULL, Types.VARCHAR.toLong(), null, 0) else add(T_STRING, 0, v, v.length)
    fun bindObject(v: Any) = add(T_OBJECT, 0, v, estimate(v))
    fun bindNull(sqlType: Int) = add(T_NULL, sqlType.toLong(), null, 0)

    private fun estimate(v: Any): Int = when (v) {
        is PooledLongArray -> 20 + 12 * v.count
        is PooledUuidArray -> 20 + 20 * v.count
        is PooledStringArray -> { var n = 20; for (i in 0 until v.count) n += 4 + (v.values[i]?.length ?: 0); n }
        is LongArray -> 20 + 12 * v.size
        is Array<*> -> { var n = 20; for (s in v) n += 4 + ((s as? String)?.length ?: 0); n }
        else -> 16
    }

    private fun add(type: Byte, l: Long, ref: Any?, bytes: Int) {
        open()
        val i = totalParameterCount
        if (i == types.size) grow()
        types[i] = type
        longs[i] = l
        refs[i] = ref
        totalParameterCount = i + 1
        parameterCount++
        estimatedBytes += bytes + 4
    }

    private fun grow() {
        val n = types.size * 2
        types = types.copyOf(n); longs = longs.copyOf(n); refs = refs.copyOf(n)
    }

    /** Bind every pending parameter to [ps] with the typed setters. Callable again for a retry: values are kept. */
    fun bind(ps: PreparedStatement) {
        val t = types; val l = longs; val r = refs
        for (i in 0 until totalParameterCount) {
            val idx = i + 1
            when (t[i]) {
                T_LONG -> ps.setLong(idx, l[i])
                T_INT -> ps.setInt(idx, l[i].toInt())
                T_BOOL -> ps.setBoolean(idx, l[i] != 0L)
                T_UUID -> ps.setObject(idx, r[i])
                T_STRING -> ps.setString(idx, r[i] as String)
                T_OBJECT -> ps.setObject(idx, r[i])
                T_NULL -> ps.setNull(idx, l[i].toInt())
            }
        }
    }

    /** [bind] for the [AnswerKeeper]; false when a value is one it does not send, and then nothing was. */
    internal fun bindTo(parameters: DriverParameters): Boolean {
        val t = types; val l = longs; val r = refs
        for (i in 0 until totalParameterCount) {
            val idx = i + 1
            when (t[i]) {
                T_LONG -> parameters.long(idx, l[i])
                T_INT -> parameters.int(idx, l[i].toInt())
                T_BOOL -> parameters.boolean(idx, l[i] != 0L)
                T_UUID -> parameters.uuid(idx, r[i] as UUID)
                T_STRING -> parameters.string(idx, r[i] as String)
                T_OBJECT -> if (!parameters.any(idx, r[i]!!)) return false
                T_NULL -> if (!parameters.nothing(idx, l[i].toInt())) return false
            }
        }
        return true
    }

    /**
     * Bind into pgJDBC's internal `ParameterList`, for the internal-API executor (Q1/Q2 reshape option). Same values,
     * same OIDs the PreparedStatement path sends.
     */
    fun bindTo(params: org.postgresql.core.ParameterList) {
        val t = types; val l = longs; val r = refs
        for (i in 0 until totalParameterCount) {
            val idx = i + 1
            when (t[i]) {
                T_LONG -> { val b = ByteArray(8); PooledArray.putLong(b, 0, l[i]); params.setBinaryParameter(idx, b, org.postgresql.core.Oid.INT8) }
                T_INT -> { val b = ByteArray(4); PooledArray.putInt(b, 0, l[i].toInt()); params.setBinaryParameter(idx, b, org.postgresql.core.Oid.INT4) }
                T_BOOL -> params.setLiteralParameter(idx, if (l[i] != 0L) "true" else "false", org.postgresql.core.Oid.BOOL)
                T_UUID -> { val u = r[i] as UUID; val b = ByteArray(16); PooledArray.putLong(b, 0, u.mostSignificantBits); PooledArray.putLong(b, 8, u.leastSignificantBits); params.setBinaryParameter(idx, b, org.postgresql.core.Oid.UUID) }
                T_STRING -> params.setStringParameter(idx, r[i] as String, org.postgresql.core.Oid.VARCHAR)
                T_OBJECT -> {
                    val a = r[i] as? PooledArray ?: throw UnsupportedOperationException("bindTo supports pooled arrays only")
                    val b = ByteArray(a.lengthInBytes()); a.toBytes(b, 0)
                    params.setBinaryParameter(idx, b, when (a) { is PooledLongArray -> 1016; is PooledUuidArray -> 2951; else -> 1009 })
                }
                T_NULL -> params.setNull(idx, when (l[i].toInt()) {
                    Types.BIGINT -> org.postgresql.core.Oid.INT8; Types.INTEGER -> org.postgresql.core.Oid.INT4
                    Types.VARCHAR -> org.postgresql.core.Oid.VARCHAR; else -> org.postgresql.core.Oid.UNSPECIFIED
                })
            }
        }
    }

    // ---- marks, for paging: write an operation, and take it back if it overflows the page ----

    private var markSql = 0
    private var markParams = 0
    private var markStatements = 0
    private var markOpen = false
    private var markBytes = 0L
    private var markParamCount = 0
    private var markHash = 0L

    /** Total parameters at the last [mark], i.e. before the operation being placed. */
    val markedParameterCount: Int get() = markParams

    fun mark() {
        markSql = sql.length; markParams = totalParameterCount; markStatements = statementCount
        markOpen = statementOpen; markBytes = estimatedBytes; markParamCount = parameterCount; markHash = shapeHash
    }

    fun rewindToMark() {
        sql.setLength(markSql)
        for (i in markParams until totalParameterCount) refs[i] = null
        totalParameterCount = markParams; statementCount = markStatements
        statementOpen = markOpen; estimatedBytes = markBytes; parameterCount = markParamCount; shapeHash = markHash
    }

    /** The composite SQL, interned through [cache] so a repeating shape hands pgJDBC the same String instance. */
    fun compose(cache: CompositeCache?): String = composeEntry(cache).sql

    /** The composite plus facts computed once per shape (whether the text can commit by itself). */
    fun composeEntry(cache: CompositeCache?): CompositeSql =
        if (cache == null) CompositeSql.of(sql.toString()) else cache.intern(sql, shapeHash)

    /** Clear for reuse, keeping capacity. References are dropped so a pooled builder retains nothing. */
    fun reset() {
        sql.setLength(0)
        java.util.Arrays.fill(refs, 0, totalParameterCount, null)
        totalParameterCount = 0; parameterCount = 0; statementCount = 0; statementOpen = false; estimatedBytes = 0; shapeHash = 0
    }

    /** For tests and diagnostics. Allocates. */
    fun sqlText(): String = sql.toString()

    fun parameterValue(index: Int): Any? = when (types[index]) {
        T_LONG -> longs[index]; T_INT -> longs[index].toInt(); T_BOOL -> longs[index] != 0L
        T_NULL -> null; else -> refs[index]
    }

    companion object {
        /** pgJDBC refuses more than this many parameters in ONE PreparedStatement, composite total (§1(g)). */
        const val MAX_PARAMETERS = 65_535
        private const val JSONB = "?::jsonb"
        private const val JSONB_ARRAY = "?::jsonb[]"
        private const val T_LONG: Byte = 1
        private const val T_INT: Byte = 2
        private const val T_BOOL: Byte = 3
        private const val T_UUID: Byte = 4
        private const val T_STRING: Byte = 5
        private const val T_OBJECT: Byte = 6
        private const val T_NULL: Byte = 7
    }
}

/** A composite SQL text and what is known about it, computed once per shape. */
class CompositeSql private constructor(@JvmField val sql: String, @JvmField val containsTransactionControl: Boolean, @JvmField internal val hash: Long) {
    companion object {
        fun of(sql: String, hash: Long = 0): CompositeSql = CompositeSql(sql, TransactionControl.scan(sql), hash)
    }
}

/**
 * Canonicalises composite SQL per shape: the same text always comes back as the same `String` instance (and the same
 * [CompositeSql]), so pgJDBC's per-connection statement cache, keyed by the SQL String, hits without re-hashing, its
 * execute count reaches `prepareThreshold`, and nothing is allocated per unit of work. Lookup is by the builder's
 * incremental shape hash, verified with `String.contentEquals(StringBuilder)` (a vectorised array compare).
 *
 * Lock-free reads over an immutable-entry open-addressing table. Bounded: once [capacity] shapes are cached, new
 * shapes are returned uncached and counted in [overflows] (a varying workload must not grow memory without limit, the
 * same reason pgJDBC bounds its own cache).
 */
class CompositeCache(val capacity: Int = 1024) {
    private val size = Integer.highestOneBit(capacity * 2 - 1) * 2
    private val table = java.util.concurrent.atomic.AtomicReferenceArray<CompositeSql?>(size)
    private val count = java.util.concurrent.atomic.AtomicInteger()

    @Volatile var hits = 0L; private set
    @Volatile var misses = 0L; private set
    @Volatile var overflows = 0L; private set

    val shapes: Int get() = count.get()

    fun intern(text: StringBuilder, hash: Long): CompositeSql {
        val mask = size - 1
        var slot = (hash xor (hash ushr 32)).toInt() and mask
        var probes = 0
        while (probes < size) {
            val e = table.get(slot)
            if (e == null) {
                if (count.get() >= capacity) { overflows++; return CompositeSql.of(text.toString(), hash) }
                val created = CompositeSql.of(text.toString(), hash)
                if (table.compareAndSet(slot, null, created)) { count.incrementAndGet(); misses++; return created }
                continue // lost the race; re-read this slot
            }
            if (e.hash == hash && e.sql.length == text.length && e.sql.contentEquals(text)) { hits++; return e }
            slot = (slot + 1) and mask
            probes++
        }
        overflows++
        return CompositeSql.of(text.toString(), hash)
    }
}

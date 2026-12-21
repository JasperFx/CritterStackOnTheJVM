package critterstack.storage

import org.postgresql.util.PGBinaryObject
import org.postgresql.util.PGobject
import java.util.UUID

/**
 * A pooled, over-sized backing array bound as a PostgreSQL array of exactly [count] elements.
 *
 * pgJDBC's own `setObject(i, long[])` sends the whole array, with no way to say "the first n". Marten binds
 * `PooledList<T>` with a `Count` smaller than the rented array (baseline §1.4). This is the JVM equivalent: the
 * object itself is a [PGBinaryObject], so `setObject(i, this)` reaches `PgPreparedStatement.setPGobject`, which
 * asks [lengthInBytes], allocates ONE `byte[]` of that size (the driver's allocation, the same one its own
 * `ArrayEncoding` makes for a `long[]`), and calls [toBytes]. Nothing of ours is allocated per bind.
 *
 * The wire format is PostgreSQL's binary array format (`array_recv`): ndim, has-null flag, element OID, then one
 * (length, lower-bound) pair per dimension, then length-prefixed elements, `-1` for NULL.
 *
 * An empty array is encoded as ndim = 0 (12 bytes), never as length 0: `setPGobject` binds a zero-length binary
 * object as SQL NULL.
 */
abstract class PooledArray(typeName: String, @JvmField internal val elementOid: Int) : PGobject(), PGBinaryObject {
    init {
        type = typeName
    }

    /** Number of elements bound. Slots `[0, count)` are the visible window. */
    var count: Int = 0
        internal set

    abstract val capacity: Int

    /** Zero the visible window (#5569: a rental may arrive holding another unit of work's values). */
    internal abstract fun clearWindow(n: Int)

    protected abstract fun elementBytes(i: Int): Int // -1 for NULL
    protected abstract fun writeElement(i: Int, bytes: ByteArray, offset: Int): Int // returns bytes written

    private var cachedLength = -1

    override fun lengthInBytes(): Int {
        if (count == 0) return 12
        var len = 20 // ndim, flags, oid, dim length, lower bound
        for (i in 0 until count) {
            val e = elementBytes(i)
            len += 4 + (if (e < 0) 0 else e)
        }
        cachedLength = len
        return len
    }

    override fun toBytes(bytes: ByteArray, offset: Int) {
        var p = offset
        if (count == 0) {
            p = putInt(bytes, p, 0); p = putInt(bytes, p, 0); putInt(bytes, p, elementOid)
            return
        }
        var hasNull = 0
        for (i in 0 until count) if (elementBytes(i) < 0) { hasNull = 1; break }
        p = putInt(bytes, p, 1)
        p = putInt(bytes, p, hasNull)
        p = putInt(bytes, p, elementOid)
        p = putInt(bytes, p, count)
        p = putInt(bytes, p, 1)
        for (i in 0 until count) {
            val e = elementBytes(i)
            if (e < 0) {
                p = putInt(bytes, p, -1)
            } else {
                p = putInt(bytes, p, e)
                p += writeElement(i, bytes, p)
            }
        }
    }

    override fun setByteValue(value: ByteArray, offset: Int) =
        throw UnsupportedOperationException("PooledArray is send-only")

    // Text fallback, only reached if binary send is disabled for this OID. Allocates; never on the default path.
    override fun getValue(): String? = buildString {
        append('{')
        for (i in 0 until count) {
            if (i > 0) append(',')
            appendTextElement(i, this)
        }
        append('}')
    }

    protected abstract fun appendTextElement(i: Int, sb: StringBuilder)

    // PGobject.equals/hashCode compare type+value, which would build the text form. Identity is what we want.
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
    override fun clone(): Any = throw UnsupportedOperationException()

    internal companion object {
        fun putInt(b: ByteArray, p: Int, v: Int): Int {
            b[p] = (v ushr 24).toByte(); b[p + 1] = (v ushr 16).toByte(); b[p + 2] = (v ushr 8).toByte(); b[p + 3] = v.toByte()
            return p + 4
        }

        fun putLong(b: ByteArray, p: Int, v: Long): Int {
            putInt(b, p, (v ushr 32).toInt()); putInt(b, p + 4, v.toInt())
            return p + 8
        }
    }
}

class PooledLongArray(capacity: Int) : PooledArray("_int8", 20) {
    @JvmField val values = LongArray(capacity)
    override val capacity: Int get() = values.size
    override fun clearWindow(n: Int) = values.fill(0L, 0, n)
    override fun elementBytes(i: Int) = 8
    override fun writeElement(i: Int, bytes: ByteArray, offset: Int): Int { putLong(bytes, offset, values[i]); return 8 }
    override fun appendTextElement(i: Int, sb: StringBuilder) { sb.append(values[i]) }
    operator fun set(i: Int, v: Long) { values[i] = v }
}

/** `text[]` (OID 1009). Bind `jsonb[]` as this plus `?::jsonb[]` in the SQL: jsonb is not in pgJDBC's binary set. */
class PooledStringArray(capacity: Int) : PooledArray("_text", 25) {
    @JvmField val values = arrayOfNulls<String>(capacity)
    override val capacity: Int get() = values.size
    override fun clearWindow(n: Int) = values.fill(null, 0, n)
    override fun elementBytes(i: Int): Int = values[i]?.let { Utf8.length(it) } ?: -1
    override fun writeElement(i: Int, bytes: ByteArray, offset: Int): Int = Utf8.encode(values[i]!!, bytes, offset)
    override fun appendTextElement(i: Int, sb: StringBuilder) {
        val v = values[i]
        if (v == null) sb.append("NULL") else {
            sb.append('"'); for (c in v) { if (c == '"' || c == '\\') sb.append('\\'); sb.append(c) }; sb.append('"')
        }
    }
    operator fun set(i: Int, v: String?) { values[i] = v }
}

/** `uuid[]` (OID 2951). Needs `binaryTransferEnable=UUID_ARRAY`; pgJDBC does not binary-send it by default. */
class PooledUuidArray(capacity: Int) : PooledArray("_uuid", 2950) {
    @JvmField val values = arrayOfNulls<UUID>(capacity)
    override val capacity: Int get() = values.size
    override fun clearWindow(n: Int) = values.fill(null, 0, n)
    override fun elementBytes(i: Int): Int = if (values[i] == null) -1 else 16
    override fun writeElement(i: Int, bytes: ByteArray, offset: Int): Int {
        val u = values[i]!!
        putLong(bytes, offset, u.mostSignificantBits); putLong(bytes, offset + 8, u.leastSignificantBits)
        return 16
    }
    override fun appendTextElement(i: Int, sb: StringBuilder) { sb.append(values[i] ?: "NULL") }
    operator fun set(i: Int, v: UUID?) { values[i] = v }
}

/**
 * Pooled array rentals owned by ONE unit of work (#5262/#5731): rent while building, release exactly once after the
 * unit of work ends, never per attempt, so a retry re-sends the same values. Not thread-safe by design: a session is
 * single-threaded. No ThreadLocal (JEP 444: never pool through thread locals on virtual threads).
 */
class ArrayRentals {
    private val freeLongs = ArrayDeque<PooledLongArray>()
    private val freeStrings = ArrayDeque<PooledStringArray>()
    private val freeUuids = ArrayDeque<PooledUuidArray>()
    private val rented = ArrayList<PooledArray>()

    /** Number of rentals currently out. A leak check for tests. */
    val outstanding: Int get() = rented.size

    fun rentLongs(n: Int): PooledLongArray = take(freeLongs, n) { PooledLongArray(it) }
    fun rentStrings(n: Int): PooledStringArray = take(freeStrings, n) { PooledStringArray(it) }
    fun rentUuids(n: Int): PooledUuidArray = take(freeUuids, n) { PooledUuidArray(it) }

    private inline fun <T : PooledArray> take(free: ArrayDeque<T>, n: Int, create: (Int) -> T): T {
        var found: T? = null
        for (i in free.indices) if (free[i].capacity >= n) { found = free.removeAt(i); break }
        val a = found ?: create(roundUp(n))
        a.clearWindow(n)
        a.count = n
        rented.add(a)
        return a
    }

    /** Return every rental to the pool. Call once, after the unit of work. A released array reports count 0. */
    fun releaseAll() {
        for (i in rented.indices) {
            val a = rented[i]
            a.count = 0
            @Suppress("UNCHECKED_CAST")
            when (a) {
                is PooledLongArray -> freeLongs.addLast(a)
                is PooledStringArray -> freeStrings.addLast(a)
                is PooledUuidArray -> freeUuids.addLast(a)
            }
        }
        rented.clear()
    }

    /** Test hook for #5569: hand back a rental WITHOUT clearing, so a later rent proves it zeroes its window. */
    internal fun releaseDirty(a: PooledArray) {
        rented.remove(a)
        when (a) {
            is PooledLongArray -> freeLongs.addLast(a)
            is PooledStringArray -> freeStrings.addLast(a)
            is PooledUuidArray -> freeUuids.addLast(a)
        }
    }

    private fun roundUp(n: Int): Int { var c = 16; while (c < n) c = c shl 1; return c }
}

internal object Utf8 {
    fun length(s: String): Int {
        var n = 0
        var i = 0
        val len = s.length
        while (i < len) {
            val c = s[i]
            n += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s[i + 1]) -> { i++; 4 }
                else -> 3
            }
            i++
        }
        return n
    }

    fun encode(s: String, b: ByteArray, offset: Int): Int {
        var p = offset
        var i = 0
        val len = s.length
        while (i < len) {
            val c = s[i]
            val code = c.code
            when {
                code < 0x80 -> b[p++] = code.toByte()
                code < 0x800 -> { b[p++] = (0xC0 or (code shr 6)).toByte(); b[p++] = (0x80 or (code and 0x3F)).toByte() }
                Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s[i + 1]) -> {
                    val cp = Character.toCodePoint(c, s[++i])
                    b[p++] = (0xF0 or (cp shr 18)).toByte(); b[p++] = (0x80 or ((cp shr 12) and 0x3F)).toByte()
                    b[p++] = (0x80 or ((cp shr 6) and 0x3F)).toByte(); b[p++] = (0x80 or (cp and 0x3F)).toByte()
                }
                else -> {
                    // lone surrogates become U+FFFD's encoding length-compatibly? PostgreSQL rejects them anyway.
                    b[p++] = (0xE0 or (code shr 12)).toByte(); b[p++] = (0x80 or ((code shr 6) and 0x3F)).toByte()
                    b[p++] = (0x80 or (code and 0x3F)).toByte()
                }
            }
            i++
        }
        return p - offset
    }
}

package net.jasperfx.spikes

import net.jasperfx.events.SequentialGuid
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.postgresql.PGConnection
import org.postgresql.copy.CopyIn
import java.sql.Connection
import java.time.Instant
import java.util.Random
import java.util.UUID

/** The document the experiment loads: the members of Marten's test `Target` that give a row of about 700 bytes of JSON. */
class CopyTarget {
    var id: UUID = UUID.randomUUID()
    var number: Int = 0
    var long: Long = 0
    var string: String = ""
    var anotherString: String? = null
    var flag: Boolean = false
    var double: Double = 0.0
    var date: Instant = Instant.EPOCH
    var color: String = "Red"
    var tags: List<String> = emptyList()
    var numbers: List<Int> = emptyList()
    var inner: CopyInner? = null
    var children: List<CopyInner> = emptyList()
}

class CopyInner {
    var name: String = ""
    var size: Int = 0
    var note: String? = null
}

/**
 * Issue #40: text or binary `COPY` for the bulk insert, chosen with a measurement. Both encodings write the same rows
 * (`id`, `data`, `mt_dotnet_type`, `mt_version`) into a document table the store made, through pgJDBC's
 * `CopyManager`, a `COPY` per batch of 1,000 in one transaction, as the bulk insert does. The rows of the two
 * formats are compared, so each run also checks both encoders.
 *
 * A normal run loads 20,000 documents twice per format, which is a smoke test of the encoders and too few rounds
 * to compare. The figures the docs quote come from `SPIKE_COPY_DOCS=200000 SPIKE_COPY_ROUNDS=7`. Written to
 * `build/spike-results/copy-format.md`.
 */
class CopyFormatExperiment {
    companion object {
        private const val SCHEMA = "spike_copy_format"
        private const val BATCH = 1000
        private val dataSource = TestDataSource()
        private lateinit var store: DocumentStore

        @JvmStatic @BeforeAll fun start() {
            TestSchemas.drop(dataSource, SCHEMA)
            store = DocumentStore.forOptions(
                StoreOptions.builder(dataSource).databaseSchemaName(SCHEMA).registerDocumentType(CopyTarget::class.java).build())
            store.storage.applyAllConfiguredChangesToDatabase()
        }

        @JvmStatic @AfterAll fun stop() {
            store.close()
            TestSchemas.drop(dataSource, SCHEMA)
        }
    }

    private val table = store.mappingFor(CopyTarget::class.java).tableName
    private val typeName = CopyTarget::class.java.name.toByteArray()

    private fun documents(count: Int): List<CopyTarget> {
        val random = Random(40)
        val words = listOf("alpha", "bravo", "char\"lie", "del\\ta", "echo\nfoxtrot", "golf\thotel", "ïndia", "ジュリエット", "kilo", "lima")
        fun text(n: Int) = (1..n).joinToString(" ") { words[random.nextInt(words.size)] }
        fun inner() = CopyInner().also { it.name = text(2); it.size = random.nextInt(1000); it.note = if (random.nextBoolean()) text(4) else null }
        return (1..count).map {
            CopyTarget().also { t ->
                t.id = UUID(random.nextLong(), random.nextLong())
                t.number = random.nextInt()
                t.long = random.nextLong()
                t.string = text(6)
                t.anotherString = if (random.nextInt(4) == 0) null else text(8)
                t.flag = random.nextBoolean()
                t.double = random.nextDouble()
                t.date = Instant.ofEpochSecond(1_700_000_000L + random.nextInt(50_000_000))
                t.color = listOf("Red", "Green", "Blue")[random.nextInt(3)]
                t.tags = (1..4).map { text(1) }
                t.numbers = (1..8).map { random.nextInt(100) }
                t.inner = inner()
                t.children = (1..3).map { inner() }
            }
        }
    }

    /** A growing byte buffer that hands what it holds to the copy once it passes 64 KB. */
    private class Out(private val copy: CopyIn?) {
        var bytes = ByteArray(128 * 1024)
        var at = 0
        var sent = 0L

        fun room(n: Int) {
            if (at + n > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, at + n))
        }

        fun byte(b: Int) { room(1); bytes[at++] = b.toByte() }
        fun short(v: Int) { room(2); bytes[at++] = (v shr 8).toByte(); bytes[at++] = v.toByte() }
        fun int(v: Int) { room(4); bytes[at++] = (v shr 24).toByte(); bytes[at++] = (v shr 16).toByte(); bytes[at++] = (v shr 8).toByte(); bytes[at++] = v.toByte() }
        fun long(v: Long) { int((v ushr 32).toInt()); int(v.toInt()) }
        fun raw(b: ByteArray) { room(b.size); System.arraycopy(b, 0, bytes, at, b.size); at += b.size }

        fun rowDone() { if (at >= 64 * 1024) flush() }

        fun flush() {
            if (at == 0) return
            copy?.writeToCopy(bytes, 0, at)
            sent += at
            at = 0
        }
    }

    private interface Format {
        val name: String
        fun begin(out: Out) {}
        fun row(out: Out, id: UUID, json: ByteArray, typeName: ByteArray, version: UUID)
        fun end(out: Out) {}
    }

    /** PostgreSQL's binary copy format: a header, then per row a field count and a length before each value. */
    private object Binary : Format {
        override val name = "binary"
        private val signature = byteArrayOf('P'.code.toByte(), 'G'.code.toByte(), 'C'.code.toByte(), 'O'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte(), '\n'.code.toByte(), 0xFF.toByte(), '\r'.code.toByte(), '\n'.code.toByte(), 0)

        override fun begin(out: Out) { out.raw(signature); out.int(0); out.int(0) }

        override fun row(out: Out, id: UUID, json: ByteArray, typeName: ByteArray, version: UUID) {
            out.short(4)
            out.int(16); out.long(id.mostSignificantBits); out.long(id.leastSignificantBits)
            out.int(json.size + 1); out.byte(1); out.raw(json) // jsonb: its version byte, then the text
            out.int(typeName.size); out.raw(typeName)
            out.int(16); out.long(version.mostSignificantBits); out.long(version.leastSignificantBits)
        }

        override fun end(out: Out) { out.short(-1) }
    }

    /** PostgreSQL's text copy format: a tab between values, a line per row, and a backslash before what would end either. */
    private object Text : Format {
        override val name = "text"

        override fun row(out: Out, id: UUID, json: ByteArray, typeName: ByteArray, version: UUID) {
            uuid(out, id); out.byte('\t'.code)
            escaped(out, json); out.byte('\t'.code)
            escaped(out, typeName); out.byte('\t'.code)
            uuid(out, version); out.byte('\n'.code)
        }

        private val hex = "0123456789abcdef".toByteArray()

        private fun uuid(out: Out, value: UUID) {
            out.room(36)
            val b = out.bytes
            var at = out.at
            fun digits(v: Long, count: Int) {
                var shift = (count - 1) * 4
                while (shift >= 0) { b[at++] = hex[((v ushr shift) and 0xF).toInt()]; shift -= 4 }
            }
            val hi = value.mostSignificantBits
            val lo = value.leastSignificantBits
            digits(hi ushr 32, 8); b[at++] = '-'.code.toByte()
            digits(hi ushr 16, 4); b[at++] = '-'.code.toByte()
            digits(hi, 4); b[at++] = '-'.code.toByte()
            digits(lo ushr 48, 4); b[at++] = '-'.code.toByte()
            digits(lo, 12)
            out.at = at
        }

        private fun escaped(out: Out, value: ByteArray) {
            out.room(value.size * 2)
            val b = out.bytes
            var at = out.at
            for (c in value) {
                when (c.toInt()) {
                    '\\'.code -> { b[at++] = '\\'.code.toByte(); b[at++] = '\\'.code.toByte() }
                    '\t'.code -> { b[at++] = '\\'.code.toByte(); b[at++] = 't'.code.toByte() }
                    '\n'.code -> { b[at++] = '\\'.code.toByte(); b[at++] = 'n'.code.toByte() }
                    '\r'.code -> { b[at++] = '\\'.code.toByte(); b[at++] = 'r'.code.toByte() }
                    else -> b[at++] = c
                }
            }
            out.at = at
        }
    }

    private fun copySql(format: Format): String {
        val sql = SqlText().append("COPY ").appendIdentifier(table).append(" (id, data, mt_dotnet_type, mt_version) FROM STDIN")
        if (format === Binary) sql.append(" BINARY")
        return sql.toString()
    }

    private fun truncate() = dataSource.connection.use { conn ->
        conn.createStatement().use { it.execute(SqlText().append("truncate ").appendIdentifier(table).toString()) } // sql-gate: text written by SqlText from the mapping's table name
    }

    /** Load [documents] as the bulk insert does: one transaction, a `COPY` per batch. Answers the bytes sent. */
    private fun load(format: Format, documents: List<CopyTarget>, versions: List<UUID>): Long = dataSource.connection.use { conn: Connection ->
        conn.autoCommit = false
        val api = conn.unwrap(PGConnection::class.java).copyAPI
        val sql = copySql(format)
        var sent = 0L
        var at = 0
        while (at < documents.size) {
            val until = minOf(at + BATCH, documents.size)
            val copy = api.copyIn(sql) // sql-gate: text written by SqlText from the mapping's table name and names written in this file
            val out = Out(copy)
            format.begin(out)
            for (i in at until until) {
                format.row(out, documents[i].id, store.serializer.toJsonBytes(documents[i]), typeName, versions[i])
                out.rowDone()
            }
            format.end(out)
            out.flush()
            copy.endCopy()
            sent += out.sent
            at = until
        }
        conn.commit()
        sent
    }

    /** The same encoding into nothing: what the client spends before a byte reaches the wire. */
    private fun encodeOnly(format: Format, documents: List<CopyTarget>, versions: List<UUID>) {
        val out = Out(null)
        format.begin(out)
        for (i in documents.indices) {
            format.row(out, documents[i].id, store.serializer.toJsonBytes(documents[i]), typeName, versions[i])
            out.rowDone()
        }
        format.end(out)
        out.flush()
    }

    private fun stored(): Pair<Long, String> = dataSource.connection.use { conn ->
        val sql = SqlText().append("select count(*), md5(string_agg(id::text || data::text || mt_dotnet_type || mt_version::text, '' order by id)) from ")
            .appendIdentifier(table).toString()
        conn.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) to (rs.getString(2) ?: "") } // sql-gate: text written by SqlText from the mapping's table name
        }
    }

    private fun millis(work: () -> Unit): Double {
        val start = System.nanoTime()
        work()
        return (System.nanoTime() - start) / 1e6
    }

    private fun median(values: List<Double>): Double = values.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

    @Test
    fun text_against_binary_copy_of_the_same_document_rows() {
        val count = (System.getenv("SPIKE_COPY_DOCS") ?: "20000").toInt()
        val rounds = (System.getenv("SPIKE_COPY_ROUNDS") ?: "2").toInt()
        val documents = documents(count)
        val versions = documents.map { SequentialGuid.nextPostgresOrder() }
        val formats = listOf(Binary, Text)
        val loadTimes = formats.associateWith { ArrayList<Double>() }
        val encodeTimes = formats.associateWith { ArrayList<Double>() }
        val bytes = HashMap<Format, Long>()
        val rows = HashMap<Format, Pair<Long, String>>()

        // one unmeasured round first, then the measured ones, the order of the formats turned round each time
        for (round in 0..rounds) {
            for (format in if (round % 2 == 0) formats else formats.reversed()) {
                truncate()
                val took = millis { bytes[format] = load(format, documents, versions) }
                val encoding = millis { encodeOnly(format, documents, versions) }
                if (round > 0) { loadTimes.getValue(format) += took; encodeTimes.getValue(format) += encoding }
                rows[format] = stored()
            }
        }

        assertEquals(count.toLong(), rows.getValue(Binary).first)
        assertEquals(rows.getValue(Binary), rows.getValue(Text), "the rows a text copy leaves against the rows a binary copy leaves")

        // the same documents through sessions, a save per batch, for scale
        truncate()
        val throughSessions = millis {
            for (batch in documents.chunked(BATCH)) store.lightweightSession().use { session -> batch.forEach { session.store(it) }; session.saveChanges() }
        }

        val jsonBytes = documents.sumOf { store.serializer.toJsonBytes(it).size.toLong() }
        val version = dataSource.connection.use { c -> c.createStatement().use { st -> st.executeQuery("show server_version").use { rs -> rs.next(); rs.getString(1) } } }
        Results.line("copy-format", "$count documents, ${jsonBytes / count} bytes of JSON each on average, a COPY per $BATCH in one transaction, " +
            "median of $rounds measured rounds after one unmeasured, PostgreSQL $version, pgJDBC CopyManager.\n")
        Results.line("copy-format", "| Format | Load, ms | Documents a second | Encoding alone, ms | Bytes sent | Bytes a document |")
        Results.line("copy-format", "|---|---|---|---|---|---|")
        for (format in formats) {
            val load = median(loadTimes.getValue(format))
            Results.line("copy-format", "| ${format.name} | ${"%.0f".format(load)} | ${"%.0f".format(count / load * 1000)} | " +
                "${"%.0f".format(median(encodeTimes.getValue(format)))} | ${bytes.getValue(format)} | ${bytes.getValue(format) / count} |")
        }
        Results.line("copy-format", "\nEvery round, in order: " + formats.joinToString("; ") { f -> f.name + " " + loadTimes.getValue(f).joinToString(", ") { "%.0f".format(it) } } + " ms.")
        Results.line("copy-format", "The same documents through sessions (`store`, a `saveChanges()` per $BATCH), once: ${"%.0f".format(throughSessions)} ms, " +
            "${"%.0f".format(count / throughSessions * 1000)} documents a second.")
        Results.line("copy-format", "Both formats left the same $count rows (count and an md5 over id, data, mt_dotnet_type and mt_version).")
    }
}

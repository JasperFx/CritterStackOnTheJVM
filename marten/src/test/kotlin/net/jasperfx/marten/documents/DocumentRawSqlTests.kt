package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentSessionListener
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.LastModifiedMetadata
import net.jasperfx.marten.Row2
import net.jasperfx.marten.Row3
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.SoftDeletedMetadata
import net.jasperfx.marten.Version
import net.jasperfx.marten.load
import net.jasperfx.marten.query
import net.jasperfx.marten.sessions.SqlShape
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

private val NO_ID = UUID(0L, 0L)

/** The kinds of session the ported tests run on. */
enum class RawSqlSession { LIGHTWEIGHT, IDENTITY }

/** Marten's test `User`, cut to what these tests read. */
internal class RawUser(var id: UUID = NO_ID, var firstName: String = "", var lastName: String = "", var modifiedAt: Instant? = null, var age: Int = 0)
internal class RawCompany(var id: UUID = NO_ID, var name: String = "")

/** Marten's test `Target`, cut to its number. */
internal class RawTarget(var id: UUID = NO_ID, var number: Int = 0)

/** Marten's `DocWithMeta`: an int id and a Guid version member. */
internal class RawDocWithMeta(var id: Int = 0, var name: String = "", @Version var version: UUID = NO_ID)

/** Marten's `DocDetailsWithMeta`. */
internal class RawDocDetailsWithMeta(var id: Int = 0, var detail: String = "", @Version var version: UUID = NO_ID)

/** Marten's `DocWithoutMeta`. */
internal class RawDocWithoutMeta(var id: Int = 0, var name: String = "")

/** Marten's `Foo` and `Bar`: no id, so read from JSON. */
internal class RawFoo(var name: String = "")
internal class RawBar(var name: String = "")

internal class RawSoftDoc(var id: UUID = NO_ID, var name: String = "", @SoftDeletedMetadata var deleted: Boolean = false)
internal class RawStamped(var id: UUID = NO_ID, var name: String = "", @LastModifiedMetadata var lastModified: Instant? = null)
internal open class RawPerson(var id: UUID = NO_ID, var userName: String = "")
internal class RawAdmin(id: UUID = NO_ID, userName: String = "", var region: String = "") : RawPerson(id, userName)
internal class RawGuest(id: UUID = NO_ID, userName: String = "") : RawPerson(id, userName)

/** Counts the connections that are out, so a test can see a stream take one and give it back. */
internal class CountingDataSource(private val inner: DataSource) : DataSource by inner {
    val open = AtomicInteger()

    override fun getConnection(): Connection {
        val connection = inner.connection
        open.incrementAndGet()
        var closed = false
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            if (method.name == "close" && !closed) { closed = true; open.decrementAndGet() }
            try {
                method.invoke(connection, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Connection
    }
}

/**
 * Raw SQL that reads (#41, `docs/marten/RAW_SQL.md`): a query by SQL on a session and in a batch, the advanced SQL
 * calls, the stream, and the next value of a sequence.
 *
 * The first parts are Marten's tests by name: `DocumentDbTests/Reading/query_by_sql.cs`,
 * `DocumentDbTests/Reading/advanced_sql_query.cs`, `DocumentDbTests/Bugs/advanced_sql_query_scalar_reference_types.cs`
 * and `CoreTests/next_sequence_value_tests.cs`. The JSON names are the JVM's (`lastName`, where Marten's SQL says
 * `LastName`), the tables are named with their schema, and each test of a query runs on a lightweight and on an
 * identity-map session. The `_async` twins have the same bodies in Marten 10 and the JVM has one blocking path, so
 * each pair is one test here. The tests that are not ported are listed, with the reason, in the document.
 *
 * The rest is the JVM's own: the fragment rule, the filters a query by SQL does not have, how a row enters the
 * session, the placeholder rules, the batch, what a stream holds, and what `queueSqlCommand` gained from the same
 * scanner.
 */
class DocumentRawSqlTests : OneOffConfigurationsContext("documents_raw_sql") {
    private var source: DataSource? = null

    override fun dataSource(): DataSource = source ?: super.dataSource()

    private fun open(kind: RawSqlSession): DocumentSession = if (kind == RawSqlSession.LIGHTWEIGHT) store.lightweightSession() else store.identitySession()

    private fun run(vararg statements: String) = TestDataSource().connection.use { c ->
        for (sql in statements) c.createStatement().use { it.execute(sql) } // sql-gate: SQL written in this test
    }

    private fun fourUsers(session: DocumentSession) {
        session.store(RawUser(firstName = "Jeremy", lastName = "Miller"), RawUser(firstName = "Lindsey", lastName = "Miller"),
            RawUser(firstName = "Max", lastName = "Miller"), RawUser(firstName = "Frank", lastName = "Zombo"))
        session.saveChanges()
    }

    private fun sqlState(e: Throwable): String? {
        var at: Throwable? = e
        while (at != null) { if (at is SQLException) return at.sqlState; at = at.cause }
        return null
    }

    // ================================================================ Marten: DocumentDbTests/Reading/query_by_sql.cs

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_by_document_type(kind: RawSqlSession) {
        val user = RawUser()
        val company = RawCompany(name = "Megadodo Publications")
        session.store(user, company)
        session.saveChanges()

        open(kind).use { session ->
            val userFromDb = session.query(user.javaClass, "where id = ?", user.id).first()!!
            val companyFromDb = session.query(RawCompany::class.java, "where id = ?", company.id).first()!!
            assertEquals(user.id, userFromDb.id)
            assertEquals(company.name, companyFromDb.name)
        }
    }

    /** Also Marten's `query_by_one_parameter_async`. */
    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_by_one_parameter(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val firstNames = session.query<RawUser>("where data ->> 'lastName' = ?", "Miller").map { it.firstName }.sorted()
        assertEquals(listOf("Jeremy", "Lindsey", "Max"), firstNames)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_by_one_parameter_async_custom_placeholder(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val firstNames = session.query(RawUser::class.java, '$', "where data ->> 'lastName' = $", "Miller").map { it!!.firstName }.sorted()
        assertEquals(listOf("Jeremy", "Lindsey", "Max"), firstNames)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_ignores_case_of_where_keyword(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val firstNames = session.query<RawUser>("WHERE data ->> 'lastName' = ?", "Miller").map { it.firstName }.sorted()
        assertEquals(listOf("Jeremy", "Lindsey", "Max"), firstNames)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_by_one_named_parameter(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val firstNames = session.query<RawUser>("where data ->> 'lastName' = :Name", mapOf("Name" to "Miller")).map { it.firstName }.sorted()
        assertEquals(listOf("Jeremy", "Lindsey", "Max"), firstNames)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_by_two_parameters(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val user = session.query<RawUser>("where data ->> 'firstName' = ? and data ->> 'lastName' = ?", "Jeremy", "Miller").single()
        assertEquals("Jeremy", user.firstName)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_by_two_named_parameters(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val user = session.query<RawUser>("where data ->> 'firstName' = :FirstName and data ->> 'lastName' = :LastName",
            mapOf("FirstName" to "Jeremy", "LastName" to "Miller")).single()
        assertEquals("Jeremy", user.firstName)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_two_fields_by_one_named_parameter(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val user = session.query<RawUser>("where data ->> 'firstName' = :Name or data ->> 'lastName' = :Name", mapOf("Name" to "Jeremy")).single()
        assertEquals("Jeremy", user.firstName)
    }

    /**
     * Marten types a null by its property's declared type; a map's null has none, so the SQL says what it is
     * (`:lastName::text is null`), which is the one change to Marten's statement.
     */
    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_with_null_named_parameter_GH_3045(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val sql = "where (:lastName::text is null or data ->> 'lastName' = :lastName)"

        // when :lastName is null, the "is null" check is true, so every user is returned
        val everyone: Map<String, String?> = mapOf("lastName" to null)
        assertEquals(4, session.query<RawUser>(sql, everyone).size)

        // when :lastName has a value, only the matching users are returned
        val filtered = session.query<RawUser>(sql, mapOf("lastName" to "Miller")).sortedBy { it.firstName }
        assertEquals(3, filtered.size)
        assertEquals("Jeremy", filtered[0].firstName)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_for_multiple_documents(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val firstNames = session.query<RawUser>("where data ->> 'lastName' = 'Miller'").map { it.firstName }.sorted()
        assertEquals(listOf("Jeremy", "Lindsey", "Max"), firstNames)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_for_multiple_documents_with_ordering(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val firstNames = session.query<RawUser>("where data ->> 'lastName' = 'Miller' order by data ->> 'firstName'").map { it.firstName }
        assertEquals(listOf("Jeremy", "Lindsey", "Max"), firstNames)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_for_single_document(kind: RawSqlSession) = open(kind).use { session ->
        val u = RawUser(firstName = "Jeremy", lastName = "Miller")
        session.store(u)
        session.saveChanges()

        val user = session.query<RawUser>("where data ->> 'firstName' = 'Jeremy'").single()
        assertEquals("Miller", user.lastName)
        assertEquals(u.id, user.id)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_for_single_document_where_clause_trimmed(kind: RawSqlSession) = open(kind).use { session ->
        val u = RawUser(firstName = "Jeremy", lastName = "Miller")
        session.store(u)
        session.saveChanges()

        val user = session.query<RawUser>("\nwhere data ->> 'firstName' = 'Jeremy'").single()
        assertEquals("Miller", user.lastName)
        assertEquals(u.id, user.id)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_with_select_in_query(kind: RawSqlSession) = open(kind).use { session ->
        val u = RawUser(firstName = "Jeremy", lastName = "Miller")
        session.store(u)
        session.saveChanges()

        val user = session.query<RawUser>("select data from documents_raw_sql.mt_doc_rawuser where data ->> 'firstName' = 'Jeremy'").single()
        assertEquals("Miller", user.lastName)
        assertEquals(u.id, user.id)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun query_with_select_in_query_async(kind: RawSqlSession) = open(kind).use { session ->
        val time = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        val u = RawUser(firstName = "Jeremy", lastName = "Miller", modifiedAt = time, age = 28)
        session.store(u)
        session.saveChanges()

        val user = session.query<RawUser>("select data from documents_raw_sql.mt_doc_rawuser where data ->> 'firstName' = 'Jeremy'").single()
        assertEquals("Miller", user.lastName)
        assertEquals(u.id, user.id)

        assertEquals(u.id, session.query<UUID>("SELECT id from documents_raw_sql.mt_doc_rawuser").single())
        assertEquals(time, session.query<Instant>("SELECT (data ->> 'modifiedAt')::timestamptz from documents_raw_sql.mt_doc_rawuser").single())
        assertEquals(u.firstName, session.query<String>("SELECT (data ->> 'firstName') from documents_raw_sql.mt_doc_rawuser").single())
        assertEquals(u.age, session.query<Int>("SELECT (data ->> 'age')::integer from documents_raw_sql.mt_doc_rawuser").single())
    }

    @Test
    fun get_sum_of_integers_asynchronously() {
        session.store(RawTarget(number = 1), RawTarget(number = 2), RawTarget(number = 3), RawTarget(number = 4))
        session.saveChanges()

        val sum = session.query<Int>("select sum(CAST(d.data ->> 'number' as integer)) as number from documents_raw_sql.mt_doc_rawtarget as d").single()
        assertEquals(10, sum)
    }

    @Test
    fun get_count_asynchronously() {
        session.store(RawTarget(number = 1), RawTarget(number = 2), RawTarget(number = 3), RawTarget(number = 4))
        session.saveChanges()

        assertEquals(4, session.query<Int>("select count(*) from documents_raw_sql.mt_doc_rawtarget").single())
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_using_with_select(kind: RawSqlSession) = open(kind).use { session ->
        val u = RawUser(firstName = "Jeremy", lastName = "Miller", modifiedAt = Instant.now(), age = 28)
        session.store(u)
        session.saveChanges()

        val user = session.query<RawUser>(
            "with my_with_query as (select data from documents_raw_sql.mt_doc_rawuser where data ->> 'firstName' = 'Jeremy') select data from my_with_query").single()
        assertEquals("Miller", user.lastName)
        assertEquals(u.id, user.id)
    }

    // ================================================================ Marten: DocumentDbTests/Reading/advanced_sql_query.cs

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_scalar(kind: RawSqlSession) = open(kind).use { session ->
        session.store(RawDocWithMeta(id = 1, name = "Max"))
        session.saveChanges()

        val name = session.advancedSql.query<String>("select data ->> 'name' from documents_raw_sql.mt_doc_rawdocwithmeta limit 1").first()
        assertEquals("Max", name)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_multiple_scalars(kind: RawSqlSession) = open(kind).use { session ->
        val (number, text, boolean) = session.advancedSql.query(Int::class.javaObjectType, String::class.java, Boolean::class.javaObjectType,
            "select row(5), row('foo'), row(true) from (values(1)) as dummy").first()
        assertEquals(5, number)
        assertEquals("foo", text)
        assertEquals(true, boolean)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_non_document_classes_from_json(kind: RawSqlSession) = open(kind).use { session ->
        val result = session.advancedSql.query(RawFoo::class.java, RawBar::class.java,
            "select row(json_build_object('name', 'foo')), row(json_build_object('name', 'bar')) from (values(1)) as dummy").first()
        assertEquals("foo", result.first!!.name)
        assertEquals("bar", result.second!!.name)
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_documents(kind: RawSqlSession) = open(kind).use { session ->
        session.store(RawDocWithoutMeta(id = 1, name = "Max"), RawDocWithoutMeta(id = 2, name = "Anne"))
        session.saveChanges()

        val docs = session.advancedSql.query<RawDocWithoutMeta>("select id, data from documents_raw_sql.mt_doc_rawdocwithoutmeta order by data ->> 'name'")
        assertEquals(listOf("Anne", "Max"), docs.map { it.name })
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_documents_and_will_set_metadata_on_result_documents(kind: RawSqlSession) {
        session.store(RawDocWithMeta(id = 1, name = "Max"))
        session.saveChanges()

        open(kind).use { session ->
            val doc = session.advancedSql.query<RawDocWithMeta>(
                "select id, data, mt_version from documents_raw_sql.mt_doc_rawdocwithmeta where data ->> 'name' = 'Max'").first()
            assertEquals(1, doc.id)
            assertEquals("Max", doc.name)
            assertNotEquals(NO_ID, doc.version)
        }
    }

    private fun maxAndFriends(session: DocumentSession) {
        session.store(RawDocWithMeta(id = 1, name = "Max"), RawDocDetailsWithMeta(id = 1, detail = "Likes bees"),
            RawDocWithMeta(id = 2, name = "Michael"), RawDocDetailsWithMeta(id = 2, detail = "Is a good chess player"),
            RawDocWithMeta(id = 3, name = "Anne"), RawDocDetailsWithMeta(id = 3, detail = "Hates soap operas"),
            RawDocWithMeta(id = 4, name = "Beatrix"), RawDocDetailsWithMeta(id = 4, detail = "Likes to cook"))
        session.saveChanges()
    }

    private val relatedDocuments = """
        select
          row(a.id, a.data, a.mt_version),
          row(b.id, b.data, b.mt_version),
          row(count(*) over())
        from
          documents_raw_sql.mt_doc_rawdocwithmeta a
        left join
          documents_raw_sql.mt_doc_rawdocdetailswithmeta b on a.id = b.id
        where
          (a.data ->> 'id')::int > 1
        order by
          a.data ->> 'name'
        """

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_multiple_documents_and_scalar(kind: RawSqlSession) {
        maxAndFriends(session)

        open(kind).use { session ->
            val results: List<Row3<RawDocWithMeta, RawDocDetailsWithMeta, Long>> = session.advancedSql.query(
                RawDocWithMeta::class.java, RawDocDetailsWithMeta::class.java, Long::class.javaObjectType, relatedDocuments + " limit 2")

            assertEquals(2, results.size)
            assertEquals(3L, results[0].third)
            assertEquals("Anne", results[0].first!!.name)
            assertEquals("Hates soap operas", results[0].second!!.detail)
            assertEquals("Beatrix", results[1].first!!.name)
            assertEquals("Likes to cook", results[1].second!!.detail)
            assertNotEquals(NO_ID, results[0].first!!.version)
            assertNotEquals(NO_ID, results[0].second!!.version)
        }
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_query_with_parameters(kind: RawSqlSession) {
        session.store(RawDocWithMeta(id = 1, name = "Max"))
        session.saveChanges()

        open(kind).use { session ->
            val name = session.advancedSql.query<String>("select data ->> ? from documents_raw_sql.mt_doc_rawdocwithmeta limit 1", "name").first()
            // ^ as the parameter placeholder
            val name2 = session.advancedSql.query(String::class.java, '^', "select data ->> ^ from documents_raw_sql.mt_doc_rawdocwithmeta limit 1", "name").first()
            assertEquals("Max", name)
            assertEquals("Max", name2)
        }
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun can_async_stream_multiple_documents_and_scalar(kind: RawSqlSession) {
        maxAndFriends(session)

        open(kind).use { session ->
            val collected = session.advancedSql.stream(RawDocWithMeta::class.java, RawDocDetailsWithMeta::class.java, Long::class.javaObjectType, relatedDocuments)
                .use { stream -> stream.toList() }

            assertEquals(3, collected.size)
            assertEquals(listOf(3L, 3L, 3L), collected.map { it.third })
            assertEquals(listOf("Anne", "Beatrix", "Michael"), collected.map { it.first!!.name })
            assertEquals(listOf("Hates soap operas", "Likes to cook", "Is a good chess player"), collected.map { it.second!!.detail })
        }
    }

    // ================================================================ Marten: DocumentDbTests/Bugs/advanced_sql_query_scalar_reference_types.cs

    private val theData = "hello blob".toByteArray(Charsets.UTF_8)
    private val theUploadedFrom = InetAddress.getByName("203.0.113.42")
    private val theId = UUID.randomUUID()

    private fun seedBlobTable() {
        store // the schema is dropped when the store is built, so build it first
        run("create schema if not exists documents_raw_sql",
            "create table documents_raw_sql.blob (id uuid primary key, data bytea not null, media_type varchar not null, size integer not null, uploaded_from inet not null)")
        TestDataSource().connection.use { c ->
            c.prepareStatement("insert into documents_raw_sql.blob (id, data, media_type, size, uploaded_from) values (?, ?, ?, ?, ?::inet)").use { ps ->
                ps.setObject(1, theId); ps.setBytes(2, theData); ps.setString(3, "text/plain"); ps.setInt(4, theData.size); ps.setString(5, "203.0.113.42")
                ps.executeUpdate()
            }
        }
    }

    @Test
    fun can_query_single_bytea_scalar() {
        seedBlobTable()
        store.querySession().use { session ->
            val data = session.advancedSql.query<ByteArray>("select data from documents_raw_sql.blob where id = ?", theId).single()
            assertArrayEquals(theData, data)
        }
    }

    @Test
    fun can_query_single_inet_scalar() {
        seedBlobTable()
        store.querySession().use { session ->
            val uploadedFrom = session.advancedSql.query<InetAddress>("select uploaded_from from documents_raw_sql.blob where id = ?", theId).single()
            assertEquals(theUploadedFrom, uploadedFrom)
        }
    }

    @Test
    fun can_query_bytea_column_in_row_tuple() {
        seedBlobTable()
        store.querySession().use { session ->
            val (id, data, mediaType) = session.advancedSql.query(UUID::class.java, ByteArray::class.java, String::class.java,
                "select row(id), row(data), row(media_type) from documents_raw_sql.blob where id = ?", theId).single()
            assertEquals(theId, id)
            assertArrayEquals(theData, data)
            assertEquals("text/plain", mediaType)
        }
    }

    @Test
    fun can_stream_bytea_scalar() {
        seedBlobTable()
        store.querySession().use { session ->
            val results = session.advancedSql.stream(ByteArray::class.java, "select data from documents_raw_sql.blob where id = ?", theId).use { it.toList() }
            assertArrayEquals(theData, results.single())
        }
    }

    @Test
    fun can_query_single_bytea_scalar_via_raw_sql() {
        seedBlobTable()
        store.querySession().use { session ->
            val data = session.query<ByteArray>("select data from documents_raw_sql.blob where id = ?", theId).single()
            assertArrayEquals(theData, data)
        }
    }

    // ================================================================ Marten: CoreTests/next_sequence_value_tests.cs

    /** Marten's `ensureSequenceAsync`: the store first, so the schema is dropped before the sequence is made. */
    private fun ensureSequence(create: String) {
        store
        run("create schema if not exists documents_raw_sql", create)
    }

    @Test
    fun next_sequence_value_returns_sequential_ints_with_qualified_string_name() {
        ensureSequence("create sequence documents_raw_sql.seq_int_str start 1")
        store.querySession().use { session ->
            // the name can be schema-qualified ("my_schema.my_sequence")
            assertEquals(1, session.nextSequenceValue("documents_raw_sql.seq_int_str"))
            assertEquals(2, session.nextSequenceValue("documents_raw_sql.seq_int_str"))
            assertEquals(3, session.nextSequenceValue("documents_raw_sql.seq_int_str"))
        }
    }

    @Test
    fun next_sequence_value_returns_sequential_ints_with_dbobjectname() {
        ensureSequence("create sequence documents_raw_sql.seq_int_obj start 1")
        store.querySession().use { session ->
            val name = DbObjectName(schemaName, "seq_int_obj")
            assertEquals(1, session.nextSequenceValue(name))
            assertEquals(2, session.nextSequenceValue(name))
        }
    }

    @Test
    fun next_sequence_value_as_long_returns_sequential_longs_with_qualified_string_name() {
        ensureSequence("create sequence documents_raw_sql.seq_long_str start 1")
        store.querySession().use { session ->
            assertEquals(1L, session.nextSequenceValueAsLong("documents_raw_sql.seq_long_str"))
            assertEquals(2L, session.nextSequenceValueAsLong("documents_raw_sql.seq_long_str"))
        }
    }

    @Test
    fun next_sequence_value_as_long_returns_sequential_longs_with_dbobjectname() {
        ensureSequence("create sequence documents_raw_sql.seq_long_obj start 1")
        store.querySession().use { session ->
            val name = DbObjectName(schemaName, "seq_long_obj")
            assertEquals(1L, session.nextSequenceValueAsLong(name))
            assertEquals(2L, session.nextSequenceValueAsLong(name))
        }
    }

    @Test
    fun next_sequence_value_as_long_handles_values_above_int32_max() {
        // a sequence can pass Int.MAX_VALUE (2,147,483,647): the long form must take it
        ensureSequence("create sequence documents_raw_sql.seq_big start 3000000000")
        store.querySession().use { session ->
            assertEquals(3_000_000_000L, session.nextSequenceValueAsLong("documents_raw_sql.seq_big"))
            assertEquals(3_000_000_001L, session.nextSequenceValueAsLong(DbObjectName(schemaName, "seq_big")))
        }
    }

    @Test
    fun next_sequence_value_honors_start_value() {
        ensureSequence("create sequence documents_raw_sql.seq_start start 10000")
        store.querySession().use { session ->
            assertEquals(10_000, session.nextSequenceValue(DbObjectName(schemaName, "seq_start")))
            assertEquals(10_001, session.nextSequenceValue("documents_raw_sql.seq_start"))
        }
    }

    // ================================================================ the JVM's own: sequences

    @Test
    fun a_sequence_name_is_a_value_the_server_resolves_and_never_sql() {
        ensureSequence("create sequence documents_raw_sql.\"Mixed Case\" start 5")
        session.store(RawUser(firstName = "Jeremy"))
        session.saveChanges()
        store.querySession().use { session ->
            // a name that needs quotes carries them in the text form; the object name quotes its own parts
            assertEquals(5, session.nextSequenceValue("documents_raw_sql.\"Mixed Case\""))
            assertEquals(6L, session.nextSequenceValueAsLong(DbObjectName(schemaName, "Mixed Case")))

            val hostile = "documents_raw_sql.seq'); drop table documents_raw_sql.mt_doc_rawuser; --"
            val refused = assertThrows(Exception::class.java) { session.nextSequenceValue(hostile) }
            assertNotNull(sqlState(refused), "the server refused the name: $refused")
            assertEquals(1, session.query<RawUser>("order by d.id").size, "the table is still there")
            assertTrue(sql.statements().none { it.contains("drop table") }, "the name was never part of a statement's text")
        }
    }

    @Test
    fun the_int_form_fails_past_the_range_of_an_int() {
        ensureSequence("create sequence documents_raw_sql.seq_past start 3000000000")
        store.querySession().use { session ->
            val refused = assertThrows(Exception::class.java) { session.nextSequenceValue("documents_raw_sql.seq_past") }
            assertEquals("22003", sqlState(refused))
        }
    }

    // ================================================================ the JVM's own: the fragment rule

    @Test
    fun a_whole_select_starts_with_select_or_with_a_with_that_has_a_select_outside_parentheses() {
        assertTrue(SqlShape.isWholeSelect("select data from t"))
        assertTrue(SqlShape.isWholeSelect("SELECT data from t"))
        assertTrue(SqlShape.isWholeSelect("with q as (select 1) select data from q"))
        assertTrue(SqlShape.isWholeSelect("WITH q as (select 1)\nSELECT data from q"))
        assertFalse(SqlShape.isWholeSelect("where data ->> 'name' = 'x'"))
        assertFalse(SqlShape.isWholeSelect("order by d.id"))
        assertFalse(SqlShape.isWholeSelect("with q as (select 1) delete from t"), "no select outside the parentheses")
        // where the JVM leaves Marten: `with` counts only as the first word
        assertFalse(SqlShape.isWholeSelect("where data ->> 'note' = 'with select'"))
        assertFalse(SqlShape.isWholeSelect("withdrawn = true and selected = true"))
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun a_fragment_gets_a_where_unless_it_brings_one_or_orders(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        session.store(RawCompany(name = "Zombo"))
        session.saveChanges()

        assertEquals(listOf("Frank"), session.query<RawUser>("d.data ->> 'lastName' = ?", "Zombo").map { it.firstName }, "a bare condition")
        assertEquals(listOf("Frank", "Jeremy", "Lindsey", "Max"), session.query<RawUser>("order by d.data ->> 'firstName'").map { it.firstName })
        assertEquals(listOf("Lindsey", "Jeremy"), session.query<RawUser>("ORDER BY d.data ->> 'firstName' desc limit 2 offset 1").map { it.firstName })
        // a fragment that holds " where " without starting with it goes behind a space (Marten glues it to the alias)
        assertEquals(listOf("Frank"), session.query<RawUser>(
            ", documents_raw_sql.mt_doc_rawcompany as c where c.data ->> 'name' = d.data ->> 'lastName'").map { it.firstName })
        // a literal that says "with … select" is still a fragment (Marten takes it for a whole select)
        assertEquals(emptyList<String>(), session.query<RawUser>("where d.data ->> 'lastName' = 'with select'").map { it.firstName })

        val composite = sql.statements().last { it.contains("'Zombo'").not() && it.contains("ORDER BY") }
        assertTrue(composite.startsWith("select d.data from ") && composite.endsWith(" as d ORDER BY d.data ->> 'firstName' desc limit 2 offset 1"), composite)
    }

    @Test
    fun as_in_marten_a_fragment_that_starts_with_limit_gets_a_where_and_fails() {
        fourUsers(session)
        val refused = assertThrows(Exception::class.java) { session.query<RawUser>("limit 2") }
        assertEquals("42601", sqlState(refused))
    }

    @Test
    fun a_scalar_is_read_from_a_whole_select_only() {
        fourUsers(session)
        val before = session.requestCount
        val refused = assertThrows(IllegalArgumentException::class.java) { session.query<Int>("where d.data ->> 'lastName' = 'Miller'") }
        assertTrue(refused.message!!.contains("whole select"), refused.message)
        assertEquals(before, session.requestCount, "nothing was sent")
    }

    // ================================================================ the JVM's own: no filter is added, as in Marten

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun a_fragment_on_a_multi_tenanted_type_returns_every_tenants_documents_unless_it_says_otherwise(kind: RawSqlSession) {
        storeOptions { it.document(RawCompany::class.java) { m -> m.multiTenanted() } }
        store.lightweightSession("green").use { s -> s.store(RawCompany(name = "Green one"), RawCompany(name = "Green two")); s.saveChanges() }
        store.lightweightSession("blue").use { s -> s.store(RawCompany(name = "Blue one")); s.saveChanges() }

        val options = SessionOptions.builder().tenantId("green").build()
        (if (kind == RawSqlSession.LIGHTWEIGHT) store.lightweightSession(options) else store.identitySession(options)).use { session ->
            assertEquals(listOf("Blue one", "Green one", "Green two"), session.query<RawCompany>("order by d.data ->> 'name'").map { it.name },
                "no tenant filter: Marten adds none to a query by SQL")
            assertEquals(listOf("Green one", "Green two"),
                session.query<RawCompany>("where d.tenant_id = ? order by d.data ->> 'name'", session.tenantId).map { it.name })
            assertEquals(3L, session.advancedSql.query<Long>("select count(*) from documents_raw_sql.mt_doc_rawcompany").single())
        }
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun a_fragment_on_a_soft_deleted_type_returns_the_deleted_documents_unless_it_says_otherwise(kind: RawSqlSession) {
        storeOptions { it.document(RawSoftDoc::class.java) { m -> m.softDeleted() } }
        val gone = RawSoftDoc(name = "gone")
        session.store(RawSoftDoc(name = "kept"), gone)
        session.saveChanges()
        session.delete(gone)
        session.saveChanges()

        open(kind).use { session ->
            val all = session.query<RawSoftDoc>("order by d.data ->> 'name'")
            assertEquals(listOf("gone" to true, "kept" to false), all.map { it.name to it.deleted }, "no soft-delete filter, and the member says which is deleted")
            assertEquals(listOf("kept"), session.query<RawSoftDoc>("where d.mt_deleted = false").map { it.name })
        }
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun a_fragment_on_a_hierarchy_returns_every_class_and_a_sub_class_is_asked_for_by_its_type_column(kind: RawSqlSession) {
        storeOptions { it.document(RawPerson::class.java) { m -> m.addSubClass(RawAdmin::class.java).addSubClass(RawGuest::class.java) } }
        session.store(RawPerson(userName = "b-person"), RawAdmin(userName = "a-admin", region = "north"), RawGuest(userName = "c-guest"))
        session.saveChanges()

        open(kind).use { session ->
            val everyone = session.query<RawPerson>("order by d.data ->> 'userName'")
            assertEquals(listOf(RawAdmin::class.java, RawPerson::class.java, RawGuest::class.java), everyone.map { it.javaClass })
            assertEquals("north", (everyone[0] as RawAdmin).region)

            val admins = session.query<RawAdmin>("where d.mt_doc_type = ?", store.mappingFor(RawPerson::class.java).aliasFor(RawAdmin::class.java))
            assertEquals(listOf("a-admin"), admins.map { it.userName })

            // no sub-class filter is added, so a fragment for a sub-class that matches another class's row is refused
            val refused = assertThrows(ClassCastException::class.java) { session.query<RawGuest>("order by d.data ->> 'userName'") }
            assertTrue(refused.message!!.contains("mt_doc_type"), refused.message)

            val advanced = session.advancedSql.query<RawPerson>(
                "select id, data, mt_doc_type from documents_raw_sql.mt_doc_rawperson order by data ->> 'userName' desc")
            assertEquals(listOf(RawGuest::class.java, RawPerson::class.java, RawAdmin::class.java), advanced.map { it.javaClass })
        }
    }

    // ================================================================ the JVM's own: how a row enters the session

    @Test
    fun a_fragments_documents_go_through_the_identity_map() {
        fourUsers(session)
        store.identitySession().use { session ->
            val frank = session.query<RawUser>("where d.data ->> 'firstName' = ?", "Frank").single()
            assertSame(frank, session.load<RawUser>(frank.id), "a load answers with the document the query read")
            assertSame(frank, session.query<RawUser>("where d.data ->> 'lastName' = 'Zombo'").single(), "and so does a second query")
            assertSame(frank, session.advancedSql.query<RawUser>("select id, data from documents_raw_sql.mt_doc_rawuser where id = ?", frank.id).single())
            val row = session.advancedSql.query(RawUser::class.java, Long::class.javaObjectType,
                "select row(id, data), row(1) from documents_raw_sql.mt_doc_rawuser where id = ?", frank.id).single()
            assertSame(frank, row.first)
            session.advancedSql.stream(RawUser::class.java, "select id, data from documents_raw_sql.mt_doc_rawuser where id = ?", frank.id).use { stream ->
                assertSame(frank, stream.toList().single())
            }
            // a whole select is deserialized from its first column and never meets the session, as in Marten
            assertNotSame(frank, session.query<RawUser>("select data from documents_raw_sql.mt_doc_rawuser where id = ?", frank.id).single())
        }
        store.lightweightSession().use { session ->
            val first = session.query<RawUser>("where d.data ->> 'firstName' = ?", "Frank").single()
            assertNotSame(first, session.query<RawUser>("where d.data ->> 'firstName' = ?", "Frank").single(), "a lightweight session keeps nothing")
        }
    }

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun a_document_read_by_sql_has_its_version_tracked_and_can_be_written_back(kind: RawSqlSession) {
        session.store(RawDocWithMeta(id = 7, name = "Max"))
        session.saveChanges()

        open(kind).use { session ->
            val doc = session.query<RawDocWithMeta>("where d.data ->> 'name' = ?", "Max").single()
            assertNotEquals(NO_ID, doc.version, "the member is set from the column")
            assertEquals(doc.version, session.versionFor(doc), "and the session knows the version it will expect")
            doc.name = "Maxine"
            session.store(doc)
            session.saveChanges()
        }
        open(kind).use { session ->
            // a whole select reads the JSON alone: no version is tracked
            val copy = session.query<RawDocWithMeta>("select data from documents_raw_sql.mt_doc_rawdocwithmeta").single()
            assertEquals("Maxine", copy.name)
            assertNull(session.versionFor(copy))
        }
    }

    @Test
    fun a_fragment_sets_the_metadata_members_a_load_sets() {
        val stamped = RawStamped(name = "stamped")
        session.store(stamped)
        session.saveChanges()
        store.querySession().use { session ->
            val loaded = session.load<RawStamped>(stamped.id)!!
            val queried = session.query<RawStamped>("where d.id = ?", stamped.id).single()
            assertNotNull(queried.lastModified)
            assertEquals(loaded.lastModified, queried.lastModified)
            val advanced = session.advancedSql.query(RawStamped::class.java, String::class.java,
                "select row(id, data, mt_last_modified), row('x') from documents_raw_sql.mt_doc_rawstamped").single()
            assertEquals(loaded.lastModified, advanced.first!!.lastModified, "the time read from a row value is the same moment")
        }
    }

    @Test
    fun the_listeners_hear_of_a_document_a_query_by_sql_loads() {
        fourUsers(session)
        val heard = ArrayList<Any>()
        val listener = object : DocumentSessionListener {
            override fun documentLoaded(id: Any, document: Any) { heard.add(id) }
        }
        store.identitySession(SessionOptions.builder().listener(listener).build()).use { session ->
            val millers = session.query<RawUser>("where d.data ->> 'lastName' = ?", "Miller")
            assertEquals(millers.map { it.id }.toSet(), heard.toSet())
            session.query<RawUser>("where d.data ->> 'lastName' = ?", "Miller")
            assertEquals(3, heard.size, "a document the identity map already holds is not loaded again")
        }
    }

    /**
     * Marten reads a document from `id, data, …` on a lightweight and an identity-map session and from `data, …`,
     * with no id, on a query session. The JVM reads either list on every kind of session: with plain columns a first
     * column of `json` or `jsonb` is the data, and in a row value one field fewer means there is no id.
     */
    @Test
    fun advanced_sql_reads_a_document_with_its_id_column_or_without_it_on_every_kind_of_session() {
        session.store(RawDocWithMeta(id = 1, name = "Max"), RawDocWithoutMeta(id = 2, name = "Anne"))
        session.saveChanges()
        val sessions = mapOf<String, () -> net.jasperfx.marten.QuerySession>(
            "lightweight" to { store.lightweightSession() }, "identity" to { store.identitySession() }, "query" to { store.querySession() })

        for ((kind, opened) in sessions) opened().use { session ->
            val advanced = session.advancedSql
            var first: RawDocWithMeta? = null
            for (columns in listOf("id, data, mt_version", "data, mt_version", "id, data::json, mt_version", "data::json, mt_version")) {
                val plain = advanced.query<RawDocWithMeta>("select $columns from documents_raw_sql.mt_doc_rawdocwithmeta").single() // sql-gate: this test's own column lists
                val inRow = advanced.query(RawDocWithMeta::class.java, Long::class.javaObjectType,
                    "select row($columns), row(7::bigint) from documents_raw_sql.mt_doc_rawdocwithmeta").single() // sql-gate: this test's own column lists
                val streamed = advanced.stream(RawDocWithMeta::class.java, "select $columns from documents_raw_sql.mt_doc_rawdocwithmeta") // sql-gate: this test's own column lists
                    .use { it.toList().single()!! }
                for (document in listOf(plain, inRow.first!!, streamed)) {
                    assertEquals(1, document.id, "$kind: $columns")
                    assertEquals("Max", document.name, "$kind: $columns")
                    assertNotEquals(NO_ID, document.version, "$kind: $columns")
                    // the id is read from the document, so a row with no id column enters the session all the same
                    if (session is DocumentSession) assertEquals(document.version, session.versionFor(document), "$kind: $columns")
                    if (kind == "identity") assertSame(first ?: document.also { first = it }, document, "$kind: $columns")
                }
                assertEquals(7L, inRow.second)
            }
            for (columns in listOf("id, data", "data")) {
                val plain = advanced.query<RawDocWithoutMeta>("select $columns from documents_raw_sql.mt_doc_rawdocwithoutmeta").single() // sql-gate: this test's own column lists
                val inRow = advanced.query(RawDocWithoutMeta::class.java, String::class.java,
                    "select row($columns), row('x') from documents_raw_sql.mt_doc_rawdocwithoutmeta").single() // sql-gate: this test's own column lists
                assertEquals(listOf(2 to "Anne", 2 to "Anne"), listOf(plain, inRow.first!!).map { it.id to it.name }, "$kind: $columns")
            }

            // what fits neither list is refused, with the columns the type needs and the columns the SQL gave
            for (columns in listOf("id, data", "data", "mt_version, data", "id, id, data, mt_version", "id, data::text, mt_version", "data::text, mt_version")) {
                val refused = assertThrows(IllegalArgumentException::class.java, {
                    advanced.query<RawDocWithMeta>("select $columns from documents_raw_sql.mt_doc_rawdocwithmeta") // sql-gate: this test's own column lists
                }, "$kind: $columns")
                assertTrue(refused.message!!.contains("id, data, mt_version, or from data, mt_version with no id"), refused.message)
                assertTrue(refused.message!!.contains("its columns are: "), refused.message)
                assertFalse(refused.message!!.contains("Max"), "no value of a row is in the message: ${refused.message}")
            }
            for (fields in listOf("data", "id", "id, mt_version", "mt_version, id, data")) {
                val refused = assertThrows(IllegalArgumentException::class.java, {
                    advanced.query(RawDocWithMeta::class.java, Long::class.javaObjectType,
                        "select row($fields), row(1::bigint) from documents_raw_sql.mt_doc_rawdocwithmeta") // sql-gate: this test's own column lists
                }, "$kind: row($fields)")
                assertTrue(refused.message!!.contains("id, data, mt_version, or from data, mt_version with no id"), refused.message)
                assertFalse(refused.message!!.contains("Max"), "no value of a row is in the message: ${refused.message}")
            }
        }
    }

    @Test
    fun advanced_sql_names_the_columns_a_document_needs_when_the_sql_gives_too_few() {
        session.store(RawDocWithMeta(id = 1, name = "Max"))
        session.saveChanges()
        val refused = assertThrows(IllegalArgumentException::class.java) {
            session.advancedSql.query<RawDocWithMeta>("select id, data from documents_raw_sql.mt_doc_rawdocwithmeta")
        }
        assertTrue(refused.message!!.contains("id, data, mt_version"), refused.message)
        val inARow = assertThrows(IllegalArgumentException::class.java) {
            session.advancedSql.query(RawDocWithMeta::class.java, Long::class.javaObjectType, "select row(id, data), row(1) from documents_raw_sql.mt_doc_rawdocwithmeta")
        }
        assertTrue(inARow.message!!.contains("id, data, mt_version"), inARow.message)
    }

    @Test
    fun a_sql_null_is_a_null_element_and_a_missing_row_value_a_null_member() {
        session.store(RawDocWithMeta(id = 1, name = "Max"))
        session.saveChanges()
        assertEquals(listOf<Int?>(null), session.query(Int::class.javaObjectType, "select max((data ->> 'id')::int) from documents_raw_sql.mt_doc_rawdocwithmeta where false"))
        assertThrows(IllegalArgumentException::class.java) { session.query<Int>("select null::int") }
        assertEquals(listOf<RawFoo?>(null), session.advancedSql.query(RawFoo::class.java, "select null::jsonb"))

        // a left join with no match: the row value is null, and so is the member
        val row: Row2<RawDocWithMeta, RawDocDetailsWithMeta> = session.advancedSql.query(RawDocWithMeta::class.java, RawDocDetailsWithMeta::class.java,
            """select row(a.id, a.data, a.mt_version), case when b.id is null then null else row(b.id, b.data, b.mt_version) end
               from documents_raw_sql.mt_doc_rawdocwithmeta a left join documents_raw_sql.mt_doc_rawdocdetailswithmeta b on a.id = b.id""").single()
        assertEquals("Max", row.first!!.name)
        assertNull(row.second)
        assertEquals(Row2<Int, String>(null, "x"), session.advancedSql.query(Int::class.javaObjectType, String::class.java, "select row(null::int), row('x')").single())
    }

    // ================================================================ the JVM's own: placeholders and values

    @Test
    fun a_wrong_number_of_values_is_refused_before_anything_is_sent() {
        fourUsers(session)
        val before = session.requestCount
        val tooFew = assertThrows(IllegalArgumentException::class.java) { session.query<RawUser>("where d.data ->> 'firstName' = ? and d.data ->> 'lastName' = ?", "Max") }
        assertEquals("Wrong number of supplied parameters: the SQL has 2 placeholder(s) and 1 value(s) were given", tooFew.message)
        assertThrows(IllegalArgumentException::class.java) { session.query<RawUser>("where d.data ->> 'lastName' = 'Miller'", "Max") }
        assertThrows(IllegalArgumentException::class.java) { session.advancedSql.query<Long>("select count(*) from documents_raw_sql.mt_doc_rawuser where id = ?") }
        assertThrows(IllegalArgumentException::class.java) { session.advancedSql.stream(Long::class.javaObjectType, "select ?", 1, 2) }
        assertThrows(IllegalArgumentException::class.java) { session.createBatchQuery().query(RawUser::class.java, '^', "where d.id = ^") }
        assertThrows(IllegalArgumentException::class.java) { session.queueSqlCommand("delete from documents_raw_sql.mt_doc_rawuser where id = ?") }
        assertEquals(before, session.requestCount, "nothing was sent")
        assertFalse(session.pendingChanges.hasOutstandingWork(), "and nothing was queued")
    }

    @Test
    fun a_question_mark_in_a_literal_is_text_and_the_jsonb_operators_are_written_through_either_rule() {
        session.store(RawUser(firstName = "Who?", lastName = "Miller"), RawUser(firstName = "Max", lastName = "What^"))
        session.saveChanges()

        assertEquals(listOf("Miller"), session.query<RawUser>("where d.data ->> 'firstName' = 'Who?' and d.data ->> 'lastName' = ?", "Miller").map { it.lastName })
        // ?? is the driver's literal question mark: the jsonb "has this key" operator
        assertEquals(2, session.query<RawUser>("where d.data ?? 'firstName' and d.data ->> 'age' = ?", "0").size)
        // with another placeholder the operator is written as it is in SQL, and a literal is left alone
        assertEquals(listOf("Max"), session.query(RawUser::class.java, '^',
            "where d.data ? 'firstName' and d.data ->> 'lastName' = 'What^' and d.data ->> 'firstName' = ^", "Max").map { it!!.firstName })
        assertEquals(listOf("Miller"), session.query<RawUser>(
            "where d.data ? 'firstName' and d.data ->> 'firstName' = 'Who?' and d.data ->> 'lastName' = :last", mapOf("last" to "Miller")).map { it.lastName })
    }

    @Test
    fun with_another_placeholder_text_in_a_literal_an_identifier_a_dollar_quote_or_a_comment_is_sent_as_written() {
        fourUsers(session)
        val text = "select 'a^b?c' as \"x^y?z\", \$\$d^e?f\$\$ /* g^h?i */ from documents_raw_sql.mt_doc_rawuser where data ? 'firstName' and data ->> 'firstName' = ^ -- j^k?l"
        sql.clear()
        assertEquals(listOf<String?>("a^b?c"), session.advancedSql.query(String::class.java, '^', text, "Max"))
        val sent = sql.statements().last()
        assertTrue(sent.contains("select 'a^b?c' as \"x^y?z\", \$\$d^e?f\$\$ /* g^h?i */ from documents_raw_sql.mt_doc_rawuser " +
            "where data ?? 'firstName' and data ->> 'firstName' = ? -- j^k?l"), sent)

        // one placeholder, not five: the count is the driver's
        val before = session.requestCount
        assertThrows(IllegalArgumentException::class.java) { session.advancedSql.query(String::class.java, '^', text, "Max", "a", "b", "c", "d") }
        assertThrows(IllegalArgumentException::class.java) { session.queueSqlCommand('^', "update documents_raw_sql.mt_doc_rawuser set data = data where 'a^b' = 'c^d' and id = ^") }
        assertEquals(before, session.requestCount)
    }

    @Test
    fun a_named_parameter_is_matched_exactly_and_a_cast_is_left_alone() {
        fourUsers(session)
        val counted = session.advancedSql.query(Long::class.javaObjectType,
            "select count(*)::bigint from documents_raw_sql.mt_doc_rawuser where data ->> 'lastName' = :last and :one::int = 1", mapOf("last" to "Miller", "one" to 1, "unused" to 3))
        assertEquals(listOf<Long?>(3L), counted)
        // a name in another case is not the key: it stays in the SQL, and the server refuses it
        val refused = assertThrows(Exception::class.java) { session.query<RawUser>("where d.data ->> 'lastName' = :Last", mapOf("last" to "Miller")) }
        assertEquals("42601", sqlState(refused))
    }

    @Test
    fun values_are_bound_and_never_part_of_the_statement() {
        fourUsers(session)
        sql.clear()
        val hostile = "Miller' or '1'='1"
        assertEquals(0, session.query<RawUser>("where d.data ->> 'lastName' = ?", hostile).size)
        assertEquals(0, session.query<RawUser>("where d.data ->> 'lastName' = :name", mapOf("name" to hostile)).size)
        assertEquals(0, session.advancedSql.query<String>("select data ->> 'lastName' from documents_raw_sql.mt_doc_rawuser where data ->> 'lastName' = ?", hostile).size)
        assertTrue(sql.statements().isNotEmpty())
        assertTrue(sql.statements().none { it.contains("1'='1") }, "a value never reaches the statement's text: ${sql.statements()}")
    }

    @Test
    fun an_instant_and_a_null_are_bound() {
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        session.store(RawUser(firstName = "Jeremy", modifiedAt = now), RawUser(firstName = "Max", modifiedAt = now.minusSeconds(3600)))
        session.saveChanges()
        assertEquals(listOf("Max"), session.query<RawUser>("where (d.data ->> 'modifiedAt')::timestamptz < ?", now.minusSeconds(60)).map { it.firstName })
        assertEquals(0, session.query<RawUser>("where d.data ->> 'firstName' = ?", null).size)
    }

    // ================================================================ the JVM's own: the batch

    @ParameterizedTest
    @EnumSource(RawSqlSession::class)
    fun queries_by_sql_ride_in_a_batch_in_one_round_trip(kind: RawSqlSession) = open(kind).use { session ->
        fourUsers(session)
        val frank = session.query<RawUser>("where d.data ->> 'firstName' = 'Frank'").single()

        val batch = session.createBatchQuery()
        val millers = batch.query(RawUser::class.java, "where d.data ->> 'lastName' = ? order by d.data ->> 'firstName'", "Miller")
        val count = batch.query(Long::class.javaObjectType, "select count(*) from documents_raw_sql.mt_doc_rawuser")
        val named = batch.query(RawUser::class.java, "where d.data ->> 'firstName' = :first", mapOf("first" to "Frank"))
        val custom = batch.query(RawUser::class.java, '^', "where d.data ? 'firstName' and d.data ->> 'lastName' = ^", "Zombo")
        val json = batch.query(RawFoo::class.java, "select json_build_object('name', 'from json')")
        val loaded = batch.load(RawUser::class.java, frank.id)
        assertThrows(IllegalStateException::class.java) { millers.get() }

        val before = session.requestCount
        batch.execute()
        assertEquals(before + 1, session.requestCount)

        assertEquals(listOf("Jeremy", "Lindsey", "Max"), millers.get().map { it!!.firstName })
        assertEquals(listOf<Long?>(4L), count.get())
        assertEquals(listOf("Frank"), named.get().map { it!!.firstName })
        assertEquals(listOf("Frank"), custom.get().map { it!!.firstName })
        assertEquals("from json", json.get().single()!!.name)
        assertEquals(frank.id, loaded.get()!!.id)
        if (kind == RawSqlSession.IDENTITY) {
            assertSame(frank, named.get().single())
            assertSame(frank, custom.get().single())
        }
    }

    // ================================================================ the JVM's own: the stream

    @Test
    fun a_stream_reads_past_one_page_of_the_cursor_and_gives_its_connection_back_at_its_end() {
        val counting = CountingDataSource(TestDataSource())
        source = counting
        store.bulkInsert((1..700).map { RawTarget(UUID.randomUUID(), it) })
        store.lightweightSession().use { session ->
            val before = session.requestCount
            val stream = session.advancedSql.stream(RawTarget::class.java,
                "select id, data from documents_raw_sql.mt_doc_rawtarget where (data ->> 'number')::int > ? order by (data ->> 'number')::int", 0)
            assertEquals(before + 1, session.requestCount)
            assertEquals(1, counting.open.get(), "the stream holds a connection while it is open")
            val iterator = stream.iterator()
            var expected = 0
            while (iterator.hasNext()) {
                assertEquals(++expected, iterator.next()!!.number)
                if (expected < 700) assertEquals(1, counting.open.get())
            }
            assertEquals(700, expected)
            assertEquals(0, counting.open.get(), "reading the last row gives the connection back")
            stream.close()
            // the session reads on as before
            assertEquals(700L, session.advancedSql.query<Long>("select count(*) from documents_raw_sql.mt_doc_rawtarget").single())
        }
    }

    @Test
    fun closing_a_stream_gives_its_connection_back_and_closing_the_session_closes_every_stream_it_has_open() {
        val counting = CountingDataSource(TestDataSource())
        source = counting
        store.bulkInsert((1..600).map { RawTarget(UUID.randomUUID(), it) })
        val session = store.lightweightSession()
        val ordered = "select (data ->> 'number')::int from documents_raw_sql.mt_doc_rawtarget order by 1"

        session.advancedSql.stream(Int::class.javaObjectType, ordered).use { stream ->
            assertEquals(listOf(1, 2, 3), stream.limit(3).toList())
            assertEquals(1, counting.open.get())
        }
        assertEquals(0, counting.open.get(), "closing the stream gives the connection back")

        val first = session.advancedSql.stream(Int::class.javaObjectType, ordered)
        val second = session.advancedSql.stream(Int::class.javaObjectType, '^', "select (data ->> 'number')::int from documents_raw_sql.mt_doc_rawtarget where (data ->> 'number')::int > ^ order by 1", 300)
        val firstRows = first.iterator()
        val secondRows = second.iterator()
        assertEquals(1, firstRows.next())
        assertEquals(301, secondRows.next())
        assertEquals(2, counting.open.get(), "each open stream holds a connection of its own")

        session.close()
        assertEquals(0, counting.open.get(), "closing the session closed both streams and gave their connections back")
        assertFalse(firstRows.hasNext(), "a stream read on after its session closed has ended")
        assertFalse(secondRows.hasNext())
        first.close()
        second.close()
    }

    @Test
    fun a_stream_at_repeatable_read_reads_in_the_sessions_transaction_and_ends_with_it() {
        val counting = CountingDataSource(TestDataSource())
        source = counting
        store.bulkInsert((1..600).map { RawTarget(UUID.randomUUID(), it) })
        val options = SessionOptions.builder().isolationLevel(IsolationLevel.REPEATABLE_READ).build()
        store.lightweightSession(options).use { session ->
            assertEquals(600L, session.advancedSql.query<Long>("select count(*) from documents_raw_sql.mt_doc_rawtarget").single())
            assertEquals(1, counting.open.get(), "the session holds its transaction's connection")
            // another session adds a row the snapshot does not see
            store.bulkInsert(listOf(RawTarget(UUID.randomUUID(), 601)))

            val stream = session.advancedSql.stream(Int::class.javaObjectType, "select (data ->> 'number')::int from documents_raw_sql.mt_doc_rawtarget order by 1")
            assertEquals(1, counting.open.get(), "and the stream reads on it: no second connection")
            val rows = stream.iterator()
            assertEquals(1, rows.next())
            session.store(RawTarget(UUID.randomUUID(), 1000))
            session.saveChanges()
            assertFalse(rows.hasNext(), "the stream ended with the transaction")

            session.advancedSql.stream(Int::class.javaObjectType, "select (data ->> 'number')::int from documents_raw_sql.mt_doc_rawtarget order by 1").use { again ->
                assertEquals(602, again.toList().size)
            }
        }
        assertEquals(0, counting.open.get())
    }

    // ================================================================ the JVM's own: what queueSqlCommand gained

    @Test
    fun a_queued_command_with_another_placeholder_leaves_its_literals_alone() {
        val user = RawUser(firstName = "Max", lastName = "Miller")
        session.store(user)
        session.saveChanges()

        session.queueSqlCommand('^',
            "update documents_raw_sql.mt_doc_rawuser set data = jsonb_set(data, '{lastName}', to_jsonb('what?^'::text)) where data ? 'firstName' and id = ^", user.id)
        session.saveChanges()
        assertEquals("what?^", session.query<String>("select data ->> 'lastName' from documents_raw_sql.mt_doc_rawuser").single())
    }

    @Test
    fun a_queued_command_that_ends_in_a_comment_does_not_swallow_the_operation_after_it() {
        val user = RawUser(firstName = "Max", lastName = "Miller")
        session.store(user)
        session.saveChanges()

        session.queueSqlCommand("update documents_raw_sql.mt_doc_rawuser set data = jsonb_set(data, '{lastName}', '\"Mueller\"') where id = ? -- renamed", user.id)
        session.store(RawCompany(name = "stored after the comment"))
        session.saveChanges()

        assertEquals("Mueller", session.query<String>("select data ->> 'lastName' from documents_raw_sql.mt_doc_rawuser").single())
        assertEquals(listOf("stored after the comment"), session.query<RawCompany>("order by d.id").map { it.name })
    }
}

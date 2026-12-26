package net.jasperfx.marten.query

import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DeleteStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.sessions.DocumentElement
import net.jasperfx.marten.sessions.SessionImpl
import net.jasperfx.marten.storage.DocumentStorage
import net.jasperfx.marten.storage.MappedDocumentStorage
import net.jasperfx.marten.storage.StoredMembers
import net.jasperfx.marten.storage.SubClassDocumentStorage
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.ScalarReader
import org.postgresql.util.PGobject
import java.sql.ResultSet
import kotlin.reflect.KProperty1

/**
 * The statement a query sends, for a test or a diagnosis: Marten's `ToCommand()`. [sql] has a `?` for each of
 * [parameters], in order; a `jsonb` parameter is given as its JSON text and an array as a list.
 */
class QueryCommand internal constructor(val sql: String, val parameters: List<Any?>) {
    override fun toString(): String = sql
}

/**
 * A query over the documents of one type: the spike's slice of Marten's `IQueryable<T>` (issue #28). Immutable:
 * each call answers a new query, so one can be kept and run again, as a query plan is.
 *
 * ```kotlin
 * session.query(Target::class.java).where(Target::inner / Inner::number gt 5).orderBy(Target::name.asc()).toList()
 * ```
 * ```java
 * Queries.query(session, Target.class).where(member(Target::getInner).then(Inner::getNumber).gt(5)).toList();
 * ```
 *
 * The filters Marten adds by default are added: the session's tenant for a conjoined type, `mt_deleted = False`
 * for a soft-deleted one, and the class for a sub-class of a hierarchy. Documents are read as a load reads them
 * (identity map, versions, metadata members).
 */
class DocumentQuery<T : Any> internal constructor(
    private val session: SessionImpl,
    private val type: Class<T>,
    private val filters: List<FilterNode>,
    private val orderings: List<Ordering<*>>,
    private val skip: Int?,
    private val take: Int?,
) {
    /** Adds a filter; with one already there both must hold. */
    fun where(filter: Filter<in T>): DocumentQuery<T> = DocumentQuery(session, type, filters + filter.node, orderings, skip, take)

    /** Orders by these members, after the ones already given. */
    @SafeVarargs // the array is only read: a Java caller gets no unchecked warning for its generic varargs
    fun orderBy(vararg orderings: Ordering<in T>): DocumentQuery<T> = DocumentQuery(session, type, filters, this.orderings + orderings, skip, take)

    /** Marten's `Skip`. */
    fun skip(count: Int): DocumentQuery<T> = DocumentQuery(session, type, filters, orderings, count, take)

    /** Marten's `Take`. */
    fun take(count: Int): DocumentQuery<T> = DocumentQuery(session, type, filters, orderings, skip, count)

    /** The documents, in one round trip. */
    fun toList(): List<T> {
        val plan = Plan(session, type)
        val documents = DocumentElement(type, plan.storage, session)
        return session.read(ListHandler({ sql -> writeDocuments(plan, sql) }) { rs -> documents.fromSelected(rs)!! }) ?: emptyList()
    }

    /** The statement [toList] sends. */
    fun toCommand(): QueryCommand = command { sql -> writeDocuments(Plan(session, type), sql) }

    // ---- proposed, not built: every call is refused (ProposedQueryApi). One method for Count and LongCount ----

    @ProposedQueryApi fun count(): Long = proposed("count()")
    @ProposedQueryApi fun count(filter: Filter<in T>): Long = proposed("count(filter)")
    @ProposedQueryApi fun any(): Boolean = proposed("any()")
    @ProposedQueryApi fun any(filter: Filter<in T>): Boolean = proposed("any(filter)")

    /** Marten's `First`: fails with `NoSuchElementException` over no rows. */
    @ProposedQueryApi fun first(): T = proposed("first()")
    @ProposedQueryApi fun firstOrNull(): T? = proposed("firstOrNull()")

    /** Marten's `Single`: fails over no rows and over two. */
    @ProposedQueryApi fun single(): T = proposed("single()")
    @ProposedQueryApi fun singleOrNull(): T? = proposed("singleOrNull()")
    @ProposedQueryApi fun last(): T = proposed("last()")
    @ProposedQueryApi fun lastOrNull(): T? = proposed("lastOrNull()")

    @ProposedQueryApi fun <V : Number> sum(member: MemberPath<in T, V>): V = proposed("sum(member)")
    @ProposedQueryApi fun <V : Any> min(member: MemberPath<in T, V>): V? = proposed("min(member)")
    @ProposedQueryApi fun <V : Any> max(member: MemberPath<in T, V>): V? = proposed("max(member)")
    @ProposedQueryApi fun average(member: MemberPath<in T, out Number>): Double? = proposed("average(member)")
    @ProposedQueryApi fun <V : Number> sum(member: KProperty1<in T, V?>): V = proposed("sum(member)")
    @ProposedQueryApi fun <V : Any> min(member: KProperty1<in T, V?>): V? = proposed("min(member)")
    @ProposedQueryApi fun <V : Any> max(member: KProperty1<in T, V?>): V? = proposed("max(member)")
    @ProposedQueryApi fun average(member: KProperty1<in T, Number?>): Double? = proposed("average(member)")

    /** Marten's `DistinctBy`. */
    @ProposedQueryApi fun distinctBy(member: MemberPath<in T, *>): DocumentQuery<T> = proposed("distinctBy(member)")
    @ProposedQueryApi fun distinctBy(member: KProperty1<in T, *>): DocumentQuery<T> = proposed("distinctBy(member)")

    /** Marten's `SelectMany`: the elements of a collection member as the rows, filtered, ordered and projected by their own members. */
    @ProposedQueryApi fun <E : Any> selectMany(collection: CollectionPath<in T, E>): DocumentQuery<E> = proposed("selectMany(collection)")
    @ProposedQueryApi fun <E : Any> selectMany(collection: KProperty1<in T, Iterable<E>?>): DocumentQuery<E> = proposed("selectMany(collection)")

    /** Marten's `GroupBy`, by one key or several. */
    @SafeVarargs
    @ProposedQueryApi fun groupBy(vararg keys: MemberPath<in T, *>): GroupedQuery<T> = proposed("groupBy(keys)")
    @SafeVarargs
    @ProposedQueryApi fun groupBy(vararg keys: KProperty1<in T, *>): GroupedQuery<T> = proposed("groupBy(keys)")

    /** Marten's `Join`: the rows of both whose keys are equal. */
    @ProposedQueryApi fun <R : Any, K> join(other: DocumentQuery<R>, leftKey: MemberPath<in T, K>, rightKey: MemberPath<in R, K>): JoinedQuery<T, R> = proposed("join")
    @ProposedQueryApi fun <R : Any, K> leftJoin(other: DocumentQuery<R>, leftKey: MemberPath<in T, K>, rightKey: MemberPath<in R, K>): JoinedQuery<T, R> = proposed("leftJoin")
    @ProposedQueryApi fun <R : Any, K> rightJoin(other: DocumentQuery<R>, leftKey: MemberPath<in T, K>, rightKey: MemberPath<in R, K>): JoinedQuery<T, R> = proposed("rightJoin")

    /**
     * LINQ applies its operators in the order they are written, so a `Where` after a `Take` filters the page. This
     * builder has one place for each of its parts; the rows of this query as the source of a new one is this call.
     */
    @ProposedQueryApi fun asSource(): DocumentQuery<T> = proposed("asSource()")

    /**
     * Marten's `Select(x => new R { … })`: each document as an [resultType] made of the members [bindings] name.
     * The result's JSON is built by the server (`jsonb_build_object`) and read by the store's serializer.
     */
    @SafeVarargs // the array is only read
    fun <R : Any> select(resultType: Class<R>, vararg bindings: Binding<R, in T>): ProjectedQuery<R> {
        require(bindings.isNotEmpty()) { "A projection needs at least one member" }
        val all = bindings.toList()
        return ProjectedQuery(session,
            { sql ->
                val plan = Plan(session, type)
                sql.append("select ")
                writeNewObject(plan, resultType, all, sql)
                sql.append(" as data from ").appendIdentifier(plan.mapping.tableName).append(" as d")
                writeTail(plan, sql)
            },
            { rs -> rs.getString(1)?.let { session.serializer.fromJson(it, resultType) } })
    }

    /** Marten's `Select(x => x.Member)`: one member of each document. */
    fun <V : Any> select(member: MemberPath<in T, V>): ProjectedQuery<V> = scalar(member.steps)

    /** [select] for a Kotlin property reference. */
    fun <V : Any> select(property: KProperty1<in T, V?>): ProjectedQuery<V> = scalar(listOf(NamedStep(property.name)))

    @Suppress("UNCHECKED_CAST")
    private fun <V : Any> scalar(steps: List<PathStep>): ProjectedQuery<V> {
        // resolved here for the reader; resolved again when the statement is written
        val member = Plan(session, type).members.find(steps, "a projection")
        val read = scalarReader(member) as (ResultSet) -> V?
        return ProjectedQuery(session,
            { sql ->
                val plan = Plan(session, type)
                sql.append("select ").locator(plan.members.find(steps, "a projection").typedLocator)
                sql.append(" from ").appendIdentifier(plan.mapping.tableName).append(" as d")
                writeTail(plan, sql)
            },
            read)
    }

    private fun scalarReader(member: QueryMember): (ResultSet) -> Any? {
        val raw = FilterCompiler.boxed(member.type.rawClass)
        when (member.kind) {
            MemberKind.ENUM_AS_INTEGER -> {
                val constants = raw.enumConstants
                return { rs -> rs.getInt(1).let { if (rs.wasNull()) null else constants[it] } }
            }
            MemberKind.ENUM_AS_STRING -> return { rs -> rs.getString(1)?.let { session.serializer.fromJson(session.serializer.toJson(it), raw) } }
            MemberKind.ID, MemberKind.STRING, MemberKind.BOOLEAN, MemberKind.CAST -> {
                val reader = ScalarReader.of(raw) ?: throw UnsupportedOperationException(
                    "Outside the query spike's slice (docs/spikes/query-dsl/FINDINGS.md): a projection of one ${raw.simpleName} member, ${member.path}")
                return { rs -> reader.read(rs, 1) }
            }
            else -> throw UnsupportedOperationException(
                "Outside the query spike's slice (docs/spikes/query-dsl/FINDINGS.md): a projection of the member ${member.path}, which is a " +
                    member.kind.name.lowercase().replace('_', ' '))
        }
    }

    // ---- the statement: Marten's SelectorStatement ----

    private fun writeDocuments(plan: Plan<T>, sql: CommandBuilder) {
        sql.appendTemplate(plan.storage.selectAllSql) // sql-gate: the storage's own select, written once by SqlText from the mapping's table name and literals
        writeTail(plan, sql)
    }

    private fun writeTail(plan: Plan<T>, sql: CommandBuilder) {
        val where = where(plan)
        if (where != null) {
            sql.append(" where ")
            where.apply(sql)
        }
        for (i in orderings.indices) {
            if (i == 0) sql.append(" order by ") else sql.append(", ")
            val member = plan.members.find(orderings[i].steps, "an ordering")
            when (member.kind) {
                MemberKind.VALUE_COLLECTION, MemberKind.CHILD_COLLECTION, MemberKind.CHILD_DOCUMENT, MemberKind.DICTIONARY ->
                    throw IllegalArgumentException("${type.name}.${member.path} is a ${member.kind.name.lowercase().replace('_', ' ')}, which has no order")
                else -> sql.locator(member.typedLocator)
            }
            if (orderings[i].descending) sql.append(" desc")
        }
        if (skip != null) sql.append(" OFFSET ").appendParameter(skip)
        if (take != null) sql.append(" LIMIT ").appendParameter(take)
    }

    /**
     * The caller's filters with the ones the storage adds, as Marten's `Statement.ParseWhereClause` puts them
     * together. The order and the spacing differ by the case, and each is Marten's:
     *
     * - no filter of the caller's: the storage's `DefaultWhereFragment()`. One filter is written bare; several are
     *   `CompoundWhereFragment.And(params)`, whose text has two spaces after its `and`. A sub-class has its class
     *   first, then the tenant, then the soft-delete filter; the table's own type the soft-delete filter, then the
     *   tenant.
     * - a filter of the caller's on the table's own type (`MartenClosedShapeStorageRules.FilterDocuments`): the
     *   storage's filters first (soft-delete, tenant), then the caller's, in one AND that takes an AND of the
     *   caller's apart.
     * - a filter of the caller's on a sub-class (`SubClassDocumentStorage.FilterDocuments`, Weasel's `CombineAnd`):
     *   the storage's filters (class, soft-delete, tenant) go at the end of the caller's AND when it is one, and
     *   otherwise in front of the caller's filter.
     *
     * Two `where` calls are one AND with the later call first, as Marten's parser leaves them.
     */
    private fun where(plan: Plan<T>): Fragment? {
        val softDeleted = plan.mapping.deleteStyle == DeleteStyle.SOFT_DELETE
        val conjoined = plan.mapping.tenancyStyle == TenancyStyle.CONJOINED
        val subClass = plan.subClassAliases
        if (filters.isEmpty()) {
            val defaults = ArrayList<Fragment>(3)
            if (subClass != null) {
                defaults.add(DocumentTypeFilter(subClass))
                if (conjoined) defaults.add(TenantFilter(session.tenantId))
                if (softDeleted) defaults.add(ExcludeSoftDeleted)
            } else {
                if (softDeleted) defaults.add(ExcludeSoftDeleted)
                if (conjoined) defaults.add(TenantFilter(session.tenantId))
            }
            return when (defaults.size) {
                0 -> null
                1 -> defaults[0]
                else -> Compound(Compound.Separator.AND_PARAMS, defaults)
            }
        }

        val user: Fragment =
            if (filters.size == 1) plan.compiler.compile(filters[0], plan.members, true)
            else Compound(Compound.Separator.AND, filters.asReversed().map { plan.compiler.compile(it, plan.members, true) })
        val extras = ArrayList<Fragment>(3)
        if (subClass != null) extras.add(DocumentTypeFilter(subClass))
        if (softDeleted) extras.add(ExcludeSoftDeleted)
        if (conjoined) extras.add(TenantFilter(session.tenantId))
        if (extras.isEmpty()) return user
        if (subClass == null) return Compound(Compound.Separator.AND, extras).also { it.add(user) }
        if (user is Compound && user.separator == Compound.Separator.AND) {
            user.addAll(extras)
            return user
        }
        return Compound(Compound.Separator.AND, extras).also { it.add(user) }
    }

    /**
     * Marten's `NewObject`: `jsonb_build_object('key', <locator>, …)`. A pair whose member of the result can never
     * hold a null (a primitive: Marten's "non-nullable value type") goes through `jsonb_strip_nulls`, so a document
     * with no such key gives no key and not a null the result cannot take.
     */
    private fun <R : Any> writeNewObject(plan: Plan<T>, resultType: Class<R>, bindings: List<Binding<R, in T>>, sql: CommandBuilder) {
        val result = QueryMembers(plan.serializer, plan.stored, resultType, null)
        val kept = ArrayList<Pair<String, QueryMember>>()
        val stripped = ArrayList<Pair<String, QueryMember>>()
        for (binding in bindings) {
            val target = result.find(listOf(binding.target), "a projected member")
            val source = plan.members.find(binding.source, "a projection")
            when (source.kind) {
                MemberKind.ID, MemberKind.STRING, MemberKind.BOOLEAN, MemberKind.CAST, MemberKind.ENUM_AS_INTEGER, MemberKind.ENUM_AS_STRING -> {}
                else -> throw UnsupportedOperationException(
                    "Outside the query spike's slice (docs/spikes/query-dsl/FINDINGS.md): a projection of the member ${source.path}, which is a " +
                        source.kind.name.lowercase().replace('_', ' '))
            }
            if (FilterCompiler.boxed(target.type.rawClass) != FilterCompiler.boxed(source.type.rawClass)) throw IllegalArgumentException(
                "${resultType.name}.${target.path} is a ${target.declared.rawClass.simpleName}, and ${type.name}.${source.path}, which it is filled from, " +
                    "is a ${source.declared.rawClass.simpleName}")
            (if (target.declared.isPrimitive) stripped else kept).add(target.storedNames.last() to source)
        }
        when {
            stripped.isEmpty() -> { sql.append(" "); writeObject(kept, sql); sql.append(" ") }
            kept.isEmpty() -> { sql.append(" jsonb_strip_nulls("); writeObject(stripped, sql); sql.append(") ") }
            else -> {
                sql.append(" (")
                writeObject(kept, sql)
                sql.append(" || jsonb_strip_nulls(")
                writeObject(stripped, sql)
                sql.append(")) ")
            }
        }
    }

    private fun writeObject(pairs: List<Pair<String, QueryMember>>, sql: CommandBuilder) {
        sql.append("jsonb_build_object(")
        for (i in pairs.indices) {
            if (i > 0) sql.append(", ")
            sql.appendEscapedLiteral(pairs[i].first).append(", ").locator(pairs[i].second.typedLocator)
        }
        sql.append(")")
    }
}

/** A query whose rows are not documents: a projection into a class, or one member. */
class ProjectedQuery<R : Any> internal constructor(
    private val session: SessionImpl,
    private val write: (CommandBuilder) -> Unit,
    private val row: (ResultSet) -> R?,
) {
    /** The rows, in one round trip. A row is null where the member a scalar projection reads is null or missing. */
    fun toList(): List<R?> = session.read(ListHandler(write, row)) ?: emptyList()

    /** The statement [toList] sends. */
    fun toCommand(): QueryCommand = command(write)

    // ---- proposed, not built: every call is refused (ProposedQueryApi) ----

    @ProposedQueryApi fun distinct(): ProjectedQuery<R> = proposed("distinct()")
    @ProposedQueryApi fun count(): Long = proposed("count() of a projection")
    @ProposedQueryApi fun any(): Boolean = proposed("any() of a projection")
    @ProposedQueryApi fun first(): R = proposed("first() of a projection")
    @ProposedQueryApi fun firstOrNull(): R? = proposed("firstOrNull() of a projection")
    @ProposedQueryApi fun single(): R = proposed("single() of a projection")
}

/** The entry point for Java, and what the Kotlin extension calls: `Queries.query(session, Target.class)`. */
object Queries {
    /**
     * A query over the documents of [type] in [session]. An extension and not a member of the session for the
     * spike, which changes nothing in the session's code.
     */
    @JvmStatic
    fun <T : Any> query(session: QuerySession, type: Class<T>): DocumentQuery<T> {
        val impl = session as? SessionImpl ?: throw IllegalArgumentException("A query runs on a session the store opened, and this is a ${session.javaClass.name}")
        return DocumentQuery(impl, type, emptyList(), emptyList(), null, null)
    }
}

/** `session.query(Target::class.java)`: a query over the documents of [type]. */
fun <T : Any> QuerySession.query(type: Class<T>): DocumentQuery<T> = Queries.query(this, type)

/** `session.query<Target>()`. */
inline fun <reified T : Any> QuerySession.query(): DocumentQuery<T> = Queries.query(this, T::class.java)

// ---- internals ----

/** What a query needs of the store, found once per statement: the storage, the mapping and the members. */
internal class Plan<T : Any>(session: SessionImpl, type: Class<T>) {
    val serializer: StoreSerializer = session.serializer

    /** The type's storage; asking for it makes the table when the store creates its schema as it goes. */
    val storage: DocumentStorage<T> = session.core.store.documents.storageFor(type)

    /** The mapping of the table: the hierarchy's own for a sub-class. */
    val mapping: DocumentMapping<*> = when (storage) {
        is SubClassDocumentStorage<*, *> -> (storage.root as? MappedDocumentStorage<*>)?.mapping
        is MappedDocumentStorage<*> -> storage.mapping
        else -> null
    } ?: throw UnsupportedOperationException("${type.name} is stored by ${storage.javaClass.name}, which has no document table to query")

    /** For a sub-class: what `mt_doc_type` holds for it and for the classes below it. Null for the table's own type. */
    val subClassAliases: List<String>? =
        if (storage !is SubClassDocumentStorage<*, *>) null
        else listOf(mapping.aliasFor(type)) + mapping.subClasses.filter { it.documentType != type && type.isAssignableFrom(it.documentType) }.map { it.alias }

    val stored: StoredMembers = StoredMembers(serializer, session.core.store.options.databaseSchemaName)
    val members: QueryMembers = QueryMembers.forDocument(serializer, stored, type, mapping)
    val compiler: FilterCompiler = FilterCompiler(serializer, stored)
}

internal class ListHandler<R>(private val write: (CommandBuilder) -> Unit, private val row: (ResultSet) -> R) : QueryHandler<List<R>> {
    override fun configureCommand(builder: CommandBuilder) = write(builder)

    override fun handle(rs: ResultSet, index: Int): List<R> {
        val rows = ArrayList<R>()
        while (rs.next()) rows.add(row(rs))
        return rows
    }
}

private fun command(write: (CommandBuilder) -> Unit): QueryCommand {
    val builder = CommandBuilder()
    write(builder)
    val parameters = ArrayList<Any?>(builder.totalParameterCount)
    for (i in 0 until builder.totalParameterCount) {
        parameters.add(when (val value = builder.parameterValue(i)) {
            is PGobject -> value.value
            is IntArray -> value.toList()
            is LongArray -> value.toList()
            is DoubleArray -> value.toList()
            is Array<*> -> value.toList()
            else -> value
        })
    }
    return QueryCommand(builder.sqlText(), parameters)
}

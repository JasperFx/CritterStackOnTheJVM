package net.jasperfx.marten.query

import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.CommandBuilder
import org.postgresql.util.PGobject

/*
 * Marten 10.7.0's where fragments, written as Marten writes them (the text of each was compared with what the
 * interop console prints for the same query). The names in the comments are Marten's and Weasel's classes.
 *
 * What goes into a statement here, and nothing else: SQL written in this file; a member's locator, made by
 * QueryMembers from code and escaped stored names; and bound parameters. A value never becomes text.
 */

/** Weasel's `ISqlFragment`. */
internal interface Fragment {
    fun apply(sql: CommandBuilder)
}

/** Weasel's `IReversibleWhereFragment`: a fragment that has an opposite, which `!` takes in place of a `NOT(…)`. */
internal interface Reversible {
    fun reverse(): Fragment
}

/** Marten's `ICollectionAware`: a filter on an element that a filter on its collection can be made of. */
internal interface CollectionAware {
    /** Marten's `CanReduceInChildCollection` and `SupportsContainment`: an equality, which `@>` can test. */
    val supportsContainment: Boolean

    /** Marten's `PlaceIntoContainmentFilter`: put the member's value where the element holds it. */
    fun placeInto(element: MutableMap<String, Any?>)

    /** Marten's `CanBeJsonPathFilter`, with `JsonPathExistsFilter.isSafeValue`. */
    val canBeJsonPath: Boolean

    /** Marten's `BuildJsonPathFilter`: `@.member <op> $valN`, the value added to [parameters]. */
    fun writeJsonPath(text: JsonPathText, parameters: MutableMap<String, Any?>)
}

/** A member's locator: the one place a string that is not a literal of this file is appended. */
internal fun CommandBuilder.locator(member: String): CommandBuilder =
    append(member) // sql-gate: a locator QueryMembers wrote from code, the store's schema as an identifier and stored member names as escaped literals

/** A `jsonb` parameter with a bare placeholder, as Marten binds one (`NpgsqlDbType.Jsonb`): no cast in the text. */
internal fun CommandBuilder.jsonb(json: String): CommandBuilder {
    val value = PGobject()
    value.type = "jsonb"
    value.value = json
    bindObject(value)
    return append("?")
}

/** Weasel's `ComparisonFilter` over Marten's `MemberComparisonFilter`: `<typed locator> <op> ?`. */
internal class MemberComparison(
    val member: QueryMember,
    val op: String,
    /** The value as it is bound. */
    private val bound: Any,
    /** The value as the caller handed it over, which the serializer writes into a containment or a JSONPath. */
    private val raw: Any,
) : Fragment, Reversible, CollectionAware {
    override fun apply(sql: CommandBuilder) {
        sql.locator(member.typedLocator)
        when (op) {
            "=" -> sql.append(" = ")
            "!=" -> sql.append(" != ")
            ">" -> sql.append(" > ")
            ">=" -> sql.append(" >= ")
            "<" -> sql.append(" < ")
            "<=" -> sql.append(" <= ")
            else -> throw IllegalStateException("No such comparison")
        }
        Values.bind(sql, bound)
    }

    /** Weasel's `ComparisonFilter.NotOperators`. */
    override fun reverse(): Fragment = MemberComparison(member, when (op) {
        "=" -> "!="
        "!=" -> "="
        ">" -> "<="
        ">=" -> "<"
        "<" -> ">="
        else -> ">"
    }, bound, raw)

    override val supportsContainment: Boolean get() = op == "="

    override fun placeInto(element: MutableMap<String, Any?>) = Containment.place(element, member.storedNames, raw)

    override val canBeJsonPath: Boolean get() = Values.isSafeForJsonPath(raw)

    override fun writeJsonPath(text: JsonPathText, parameters: MutableMap<String, Any?>) {
        val number = parameters.size + 1
        parameters[JsonPathText.variableName(number)] = raw
        text.syntax("@.").member(member).syntax(" ").operator(op).syntax(" ").variable(number)
    }
}

/** Marten's `IsNullFilter`. */
internal class IsNull(private val member: QueryMember) : Fragment, Reversible {
    override fun apply(sql: CommandBuilder) {
        sql.locator(member.rawLocator).append(" is null")
    }

    override fun reverse(): Fragment = IsNotNull(member)
}

/** Marten's `IsNotNullFilter`. */
internal class IsNotNull(private val member: QueryMember) : Fragment, Reversible {
    override fun apply(sql: CommandBuilder) {
        sql.locator(member.rawLocator).append(" is not null")
    }

    override fun reverse(): Fragment = IsNull(member)
}

/** Marten's `BooleanFieldIsTrue`: what `Where(x => x.Flag)` becomes. */
internal class BooleanIsTrue(private val member: QueryMember) : Fragment, Reversible {
    override fun apply(sql: CommandBuilder) {
        sql.append("(").locator(member.rawLocator).append(" is not null and ").locator(member.typedLocator).append(" = True)")
    }

    override fun reverse(): Fragment = BooleanIsFalse(member)
}

/** Marten's `BooleanFieldIsFalse`: what `Where(x => !x.Flag)` becomes. A missing member counts as false. */
internal class BooleanIsFalse(private val member: QueryMember) : Fragment, Reversible {
    override fun apply(sql: CommandBuilder) {
        sql.append("(").locator(member.rawLocator).append(" is null or ").locator(member.typedLocator).append(" = False)")
    }

    override fun reverse(): Fragment = BooleanIsTrue(member)
}

/**
 * Weasel's `CompoundWhereFragment`, with its four separators. Weasel writes a separator between two spaces, and
 * two of its factories carry a space of their own, so the text has one space or two around the word depending on
 * who made the compound; the text is kept, since the statement is compared with Marten's character for character.
 */
internal class Compound(val separator: Separator, children: List<Fragment>) : Fragment {
    enum class Separator(val isAnd: Boolean) {
        /** The LINQ parser's `&&`, and `CompoundWhereFragment.And(IEnumerable)`: ` and `. */
        AND(true),

        /** `CompoundWhereFragment.And(params)`: ` and  `. */
        AND_PARAMS(true),

        /** The LINQ parser's `||`: ` or `. */
        OR(false),

        /** `CompoundWhereFragment.Or(params)`: `  or  `. */
        OR_PARAMS(false),
    }

    val children: MutableList<Fragment> = ArrayList(children.size)

    init {
        for (child in children) add(child)
    }

    /** Weasel's `Add(ISqlFragment)`: a child that is a compound of the same separator is taken apart. */
    fun add(child: Fragment) {
        if (child is Compound && child.separator == separator) for (inner in child.children) add(inner) else children.add(child)
    }

    /** Weasel's `Add(IReadOnlyList)`: the fragments as they are, at the end. */
    fun addAll(extras: List<Fragment>) {
        children.addAll(extras)
    }

    override fun apply(sql: CommandBuilder) {
        if (children.isEmpty()) return
        sql.append("(")
        children[0].apply(sql)
        for (i in 1 until children.size) {
            when (separator) {
                Separator.AND -> sql.append(" and ")
                Separator.AND_PARAMS -> sql.append(" and  ")
                Separator.OR -> sql.append(" or ")
                Separator.OR_PARAMS -> sql.append("  or  ")
            }
            children[i].apply(sql)
        }
        sql.append(")")
    }
}

/** Weasel's `NotWhereFragment`: `NOT(…)` around a fragment that has no opposite. */
internal class Not(private val inner: Fragment) : Fragment, Reversible {
    override fun apply(sql: CommandBuilder) {
        sql.append("NOT(")
        inner.apply(sql)
        sql.append(")")
    }

    override fun reverse(): Fragment = inner

    companion object {
        fun of(fragment: Fragment): Fragment = if (fragment is Reversible) fragment.reverse() else Not(fragment)
    }
}

/** Marten's `IsOneOfFilter`: `<typed locator> = ANY(?)`, the values bound as one array. */
internal class IsOneOf(private val member: QueryMember, private val array: Any) : Fragment {
    override fun apply(sql: CommandBuilder) {
        sql.locator(member.typedLocator).append(" = ANY(")
        sql.bindObject(array)
        sql.append("?)")
    }
}

/** Marten's `StringStartsWithFilter`, `StringEndsWithFilter` and `StringContainsFilter`, case-sensitive: `LIKE ?`. */
internal class Like(private val member: QueryMember, private val pattern: String) : Fragment {
    override fun apply(sql: CommandBuilder) {
        sql.locator(member.rawLocator).append(" LIKE ").appendParameter(pattern)
    }

    companion object {
        /** Marten's `StringComparisonParser.EscapeValue`. */
        fun escape(raw: String): String = raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }
}

/**
 * Marten's `ContainmentWhereFilter`: `<locator> @> ?`. Over a collection the payload is one element inside an
 * array (`[{"number":5}]`); over the document it is the document's shape (`{"tags":["a"]}`).
 */
internal class Containment(
    private val locator: String,
    val payload: MutableMap<String, Any?>,
    private val overCollection: Boolean,
    private val serializer: StoreSerializer,
    private val isNot: Boolean = false,
) : Fragment, Reversible {
    override fun apply(sql: CommandBuilder) {
        if (isNot) sql.append("NOT(")
        sql.locator(locator).append(" @> ")
        sql.jsonb(serializer.toJson(if (overCollection) listOf(payload) else payload))
        if (isNot) sql.append(")")
    }

    override fun reverse(): Fragment = Containment(locator, payload, overCollection, serializer, !isNot)

    companion object {
        /** Marten's `PlaceMemberValue`: [value] under the stored [names], one object for each name before the last. */
        @Suppress("UNCHECKED_CAST")
        fun place(target: MutableMap<String, Any?>, names: List<String>, value: Any?) {
            var at = target
            for (i in 0 until names.size - 1) {
                val child = at[names[i]] as? MutableMap<String, Any?> ?: LinkedHashMap<String, Any?>().also { at[names[i]] = it }
                at = child
            }
            at[names.last()] = value
        }
    }
}

/**
 * Marten's `JsonPathExistsFilter`: `jsonb_path_exists(d.data, '$.<collection>[*] ? (<predicate>)', ?)`, the values
 * of the predicate in one `jsonb` parameter (`{"val1":5}`).
 */
internal class JsonPathExists(
    private val collection: QueryMember,
    private val predicate: Fragment,
    private val serializer: StoreSerializer,
    private val isNot: Boolean = false,
) : Fragment, Reversible {
    override fun apply(sql: CommandBuilder) {
        val parameters = LinkedHashMap<String, Any?>()
        val path = JsonPathText().syntax("$.").member(collection).syntax("[*] ? (")
        write(path, predicate, parameters)
        path.syntax(")")
        if (isNot) sql.append("NOT(")
        // a JSONPath is a literal: its member names are the store's and its values are in the parameter beside it
        sql.append("jsonb_path_exists(d.data, ").appendEscapedLiteral(path.toString())
        if (parameters.isNotEmpty()) {
            sql.append(", ")
            sql.jsonb(serializer.toJson(parameters))
        }
        sql.append(")")
        if (isNot) sql.append(")")
    }

    override fun reverse(): Fragment = JsonPathExists(collection, predicate, serializer, !isNot)

    private fun write(text: JsonPathText, fragment: Fragment, parameters: MutableMap<String, Any?>) {
        when (fragment) {
            is Compound -> {
                text.syntax("(")
                for (i in fragment.children.indices) {
                    if (i > 0) text.syntax(if (fragment.separator.isAnd) " && " else " || ")
                    write(text, fragment.children[i], parameters)
                }
                text.syntax(")")
            }
            is CollectionAware -> fragment.writeJsonPath(text, parameters)
            else -> throw IllegalStateException("Not a JSONPath predicate")
        }
    }

    companion object {
        /** Marten's `canRender`. */
        fun canRender(fragment: Fragment): Boolean = when (fragment) {
            is Compound -> fragment.children.isNotEmpty() && fragment.children.all(::canRender)
            is CollectionAware -> fragment.canBeJsonPath
            else -> false
        }
    }
}

/**
 * Marten's `ExistsCollectionFilter`: a correlated `EXISTS` over the collection's elements, each seen as a row
 * with a `data` column under the alias `d`, so the inner filter is written as a filter on a document is.
 */
internal class ExistsInCollection(private val elementSource: String, private val inner: Fragment, private val isNot: Boolean = false) : Fragment, Reversible {
    override fun apply(sql: CommandBuilder) {
        if (isNot) sql.append("NOT(")
        sql.append("EXISTS (SELECT 1 FROM (").locator(elementSource).append(") AS d WHERE ")
        inner.apply(sql)
        sql.append(")")
        if (isNot) sql.append(")")
    }

    override fun reverse(): Fragment = ExistsInCollection(elementSource, inner, !isNot)
}

/** Marten's `CollectionIsNotEmpty`: `d.data @? '$ ? (@.<collection>[*] != null && @.<collection>[*].size() > 0)'`. */
internal class CollectionIsNotEmpty(private val collection: QueryMember) : Fragment {
    override fun apply(sql: CommandBuilder) {
        val path = JsonPathText().syntax("$ ? (@.").member(collection).syntax("[*] != null && @.").member(collection).syntax("[*].size() > 0)")
        // the driver reads ?? as the operator's question mark
        sql.append("d.data @").appendQuestionMarkOperator().append(" ").appendEscapedLiteral(path.toString())
    }
}

/** Marten's `ExcludeSoftDeletedFilter`. */
internal object ExcludeSoftDeleted : Fragment {
    override fun apply(sql: CommandBuilder) {
        sql.append("d.mt_deleted = False")
    }
}

/** Marten's `DefaultTenantFilter`: the session's tenant, bound. */
internal class TenantFilter(private val tenantId: String) : Fragment {
    override fun apply(sql: CommandBuilder) {
        sql.append("d.tenant_id = ").appendParameter(tenantId)
    }
}

/**
 * Marten's sub-class filter (`SubClassDocumentStorage.toBasicWhere`): `(d.mt_doc_type = 'alias' or …)`, the aliases
 * written as literals. An alias comes from the mapping, not from a document; it is written escaped. Marten puts the
 * parentheses whenever the class's own alias is longer than one character, whatever the number of aliases, and so
 * does this.
 */
internal class DocumentTypeFilter(private val aliases: List<String>) : Fragment {
    override fun apply(sql: CommandBuilder) {
        val parentheses = aliases[0].length > 1
        if (parentheses) sql.append("(")
        for (i in aliases.indices) {
            if (i > 0) sql.append(" or ")
            sql.append("d.mt_doc_type = ").appendEscapedLiteral(aliases[i])
        }
        if (parentheses) sql.append(")")
    }
}

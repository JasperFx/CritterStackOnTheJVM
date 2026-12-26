package net.jasperfx.marten.query

import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.storage.StoredMember
import net.jasperfx.marten.storage.StoredMemberKind
import net.jasperfx.marten.storage.StoredMembers
import net.jasperfx.weasel.SqlText
import tools.jackson.databind.JavaType

/**
 * A member of a stored document as a query reaches it: Marten's `IQueryableMember`, with the locators Marten's
 * member classes write (`StringMember`, `SimpleCastMember`, `BooleanMember`, `EnumAsIntegerMember`, the date members,
 * `ChildDocument`, `ChildCollectionMember`, `ValueCollectionMember`, `IdMember`). The kind, the column type and the
 * stored names are the mapping's own ([StoredMembers], which indexes and duplicated fields use); what is added here
 * is the table alias and the forms only a query needs.
 *
 * Every piece of a locator is written in this codebase: the alias, the operators, a column type, the store's
 * schema as an identifier, and stored member names as escaped literals. No value a caller hands over is part of one.
 */
internal class QueryMember(
    /** The path as the caller's classes declare it: `inner.number`. */
    val path: String,
    /** The names the members are stored under, from the document (or the collection's element) down. */
    val storedNames: List<String>,
    val kind: MemberKind,
    /** The type of what is written for the member. */
    val type: JavaType,
    /** The type the class declares the member with: a primitive is never null, and its boxed type may be. */
    val declared: JavaType,
    /** Marten's `RawLocator`: the member as text. */
    val rawLocator: String,
    /** Marten's `TypedLocator`: the member as its column type. */
    val typedLocator: String,
    /** The member as JSON: `->` at the last step. What a containment filter on a collection is written against. */
    val jsonLocator: String,
) {
    /** `inner.number` as a JSONPath writes it under an element: the stored names joined by dots. */
    val jsonPath: String get() = storedNames.joinToString(".")

    override fun toString(): String = "$path ($kind)"
}

/** The kinds of [QueryMember]: [StoredMemberKind], and the document's id, which is a column. */
internal enum class MemberKind {
    ID, STRING, BOOLEAN, CAST, ENUM_AS_INTEGER, ENUM_AS_STRING, DATE_TIME, DATE_TIME_OFFSET, DATE_ONLY, TIME_ONLY,
    VALUE_COLLECTION, CHILD_COLLECTION, CHILD_DOCUMENT, DICTIONARY;

    companion object {
        fun of(kind: StoredMemberKind): MemberKind = valueOf(kind.name)
    }
}

/**
 * Resolves the paths a caller wrote against a class: Marten's `DocumentQueryableMemberCollection` for a document
 * type, and its `ChildCollectionMember`'s element members for the element of a collection. The names come from the
 * store's serializer (`jsonNames`, through [StoredMembers]), never from the reference itself.
 */
internal class QueryMembers(
    private val serializer: StoreSerializer,
    private val stored: StoredMembers,
    /** The class the paths start at. */
    val type: Class<*>,
    /** The name of the id member, for a document type: it is read from the `id` column. Null for an element. */
    private val idMember: String?,
) {
    /** The member [steps] name. [what] says what it is for, for the message. */
    fun find(steps: List<PathStep>, what: String): QueryMember {
        val names = declaredNames(steps, what)
        val path = names.joinToString(".")
        if (names.size == 1 && names[0] == idMember) {
            val id = stored.find(type, path, what)
            return QueryMember(path, id.storedNames, MemberKind.ID, id.type, id.type, "d.id", "d.id", "d.id")
        }
        val member = stored.find(type, path, what)
        if (member.storedNames.any { it.contains('?') }) throw IllegalArgumentException(
            "${type.name} cannot have $what on $path: a stored name holds a question mark, which a statement cannot carry as text")
        return queryMember(member)
    }

    /** The members of the elements of the collection [member]: what a filter inside `any` is written over. */
    fun elements(member: QueryMember): QueryMembers = QueryMembers(serializer, stored, stored.elementOf(member.type).rawClass, null)

    private fun queryMember(member: StoredMember): QueryMember {
        // Marten's ChildDocument: every part before the last is read with ->, as a JSON value
        val parent = SqlText().append("d.data")
        for (i in 0 until member.storedNames.size - 1) parent.append(" -> ").appendEscapedLiteral(member.storedNames[i])
        val last = member.storedNames.last()
        val text = SqlText().appendFragment(parent.toString()).append(" ->> ").appendEscapedLiteral(last).toString()
        val json = SqlText().appendFragment(parent.toString()).append(" -> ").appendEscapedLiteral(last).toString()
        val raw: String
        val typed: String
        when (member.kind) {
            StoredMemberKind.STRING, StoredMemberKind.ENUM_AS_STRING -> { raw = text; typed = text }
            StoredMemberKind.BOOLEAN, StoredMemberKind.CAST, StoredMemberKind.ENUM_AS_INTEGER -> { raw = text; typed = stored.cast(text, member.pgType) }
            StoredMemberKind.DATE_TIME -> { raw = text; typed = stored.immutable("mt_immutable_timestamp", text) }
            StoredMemberKind.DATE_TIME_OFFSET -> { raw = text; typed = stored.immutable("mt_immutable_timestamptz", text) }
            StoredMemberKind.DATE_ONLY -> { raw = text; typed = stored.immutable("mt_immutable_date", text) }
            StoredMemberKind.TIME_ONLY -> { raw = text; typed = stored.immutable("mt_immutable_time", text) }
            StoredMemberKind.VALUE_COLLECTION -> { raw = stored.cast(text, "jsonb"); typed = stored.cast(text, member.pgType) }
            StoredMemberKind.CHILD_COLLECTION -> { raw = text; typed = json }
            StoredMemberKind.CHILD_DOCUMENT -> { raw = text; typed = json }
            StoredMemberKind.DICTIONARY -> { raw = text; typed = json }
        }
        val declared = member.steps.lastOrNull()?.declared ?: member.type
        return QueryMember(member.path, member.storedNames, MemberKind.of(member.kind), member.type, declared, raw, typed, json)
    }

    /**
     * The names the classes declare for [steps], which is what the serializer's `jsonNames` is keyed by. A property
     * reference and a part of a string path are that name already. A method is its member: the method's own name (a
     * record's accessor, a fluent getter), or the name with `get` or `is` taken off, as the serializer finds it.
     */
    private fun declaredNames(steps: List<PathStep>, what: String): List<String> {
        val names = ArrayList<String>(steps.size)
        var at: Class<*>? = type
        for (step in steps) {
            val name = when (step) {
                is NamedStep -> step.name
                is RefusedStep -> throw IllegalArgumentException("${type.name} cannot have $what: ${step.reason}")
                is MethodStep -> {
                    val known = if (at == null) emptyMap() else serializer.jsonNames(at)
                    candidates(step.method).firstOrNull { known.containsKey(it) } ?: throw IllegalArgumentException(
                        "${type.name} cannot have $what on ${step.owner ?: at?.name}.${step.method}(): it is not the getter of a member the store " +
                            "writes for ${at?.name}. The members are: ${known.keys.sorted().joinToString(", ")}")
                }
            }
            names.add(name)
            // the class the next step starts at; an unknown member is refused by the caller's find, with the store's message
            at = try {
                serializer.memberSteps(type, names.joinToString(".")).last().type.rawClass
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        return names
    }

    private fun candidates(method: String): List<String> {
        val out = ArrayList<String>(3)
        out.add(method)
        for (prefix in PREFIXES) {
            if (method.length > prefix.length && method.startsWith(prefix) && !method[prefix.length].isLowerCase()) {
                val rest = method.substring(prefix.length)
                // the JavaBeans rule: getURL is URL, getNumber is number
                out.add(if (rest.length > 1 && rest[1].isUpperCase()) rest else rest.replaceFirstChar { it.lowercaseChar() })
                out.add(rest.lowercase())
            }
        }
        return out
    }

    companion object {
        private val PREFIXES: List<String> = java.util.List.of("get", "is")

        fun forDocument(serializer: StoreSerializer, stored: StoredMembers, type: Class<*>, mapping: DocumentMapping<*>): QueryMembers =
            QueryMembers(serializer, stored, type, mapping.idMember)
    }
}

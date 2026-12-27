package net.jasperfx.marten.query

import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.storage.StoredMembers
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.SqlText
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID

/**
 * Turns what the caller wrote into Marten's fragments: the part of Marten's `WhereClauseParser` and its method
 * parsers that the spike's slice covers. A shape outside the slice is refused with [UnsupportedOperationException]
 * and never written as SQL nobody compared with Marten's.
 */
internal class FilterCompiler(private val serializer: StoreSerializer, private val stored: StoredMembers) {
    /** [node] over [members]. [atDocument] is false inside an `any`, where the members are an element's. */
    fun compile(node: FilterNode, members: QueryMembers, atDocument: Boolean): Fragment = when (node) {
        is AndNode -> Compound(Compound.Separator.AND, node.children.map { compile(it, members, atDocument) })
        is OrNode -> Compound(Compound.Separator.OR, node.children.map { compile(it, members, atDocument) })
        is NotNode -> Not.of(compile(node.child, members, atDocument))
        is CompareNode -> comparison(node, members)
        is BooleanNode -> {
            val member = members.find(node.path, "a filter")
            if (member.kind != MemberKind.BOOLEAN) throw wrongKind(members, member, "is not a boolean, so it is neither true nor false")
            if (node.expected) BooleanIsTrue(member) else BooleanIsFalse(member)
        }
        is OneOfNode -> oneOf(node, members)
        is LikeNode -> {
            if (!atDocument) throw outside("a string operator inside any(…)")
            val member = members.find(node.path, "a filter")
            if (member.kind != MemberKind.STRING) throw wrongKind(members, member, "is not a string, so it has no startsWith, endsWith or contains")
            val escaped = Like.escape(node.value)
            Like(member, when (node.shape) {
                LikeShape.STARTS_WITH -> "$escaped%"
                LikeShape.ENDS_WITH -> "%$escaped"
                LikeShape.CONTAINS -> "%$escaped%"
            })
        }
        is ContainsNode -> {
            if (!atDocument) throw outside("contains inside any(…)")
            val member = members.find(node.path, "a filter")
            if (member.kind != MemberKind.VALUE_COLLECTION) throw wrongKind(members, member,
                "is not a collection of scalars. contains on a collection of objects is outside the spike's slice")
            val value = node.value ?: throw outside("contains(null)")
            val element = stored.elementOf(member.type).rawClass
            if (!boxed(element).isInstance(serializer.unwrapped(value)) && !element.isInstance(value)) throw wrongValue(members, member, value, "holds ${element.simpleName}")
            // Marten's ContainmentWhereFilter over the document: {"tags":["a"]}
            val payload = LinkedHashMap<String, Any?>()
            Containment.place(payload, member.storedNames, listOf(value))
            Containment("d.data", payload, false, serializer)
        }
        is AnyNode -> any(node, members, atDocument)
    }

    private fun comparison(node: CompareNode, members: QueryMembers): Fragment {
        val member = members.find(node.path, "a filter")
        val value = node.value
        if (value == null) {
            // Marten's CreateComparison: a null constant is a null test
            return when (node.op) {
                "=" -> IsNull(member)
                "!=" -> IsNotNull(member)
                else -> throw IllegalArgumentException("${members.type.name}.${member.path} cannot be compared with null by ${node.op}")
            }
        }
        val comparison = MemberComparison(member, node.op, Values.bound(members.type, member, value, serializer), value)
        // Marten's BooleanMember: a nullable boolean that is not the value may also be missing
        if (member.kind == MemberKind.BOOLEAN && node.op == "!=" && !member.declared.isPrimitive)
            return Compound(Compound.Separator.OR_PARAMS, listOf(IsNull(member), comparison))
        return comparison
    }

    private fun oneOf(node: OneOfNode, members: QueryMembers): Fragment {
        val member = members.find(node.path, "a filter")
        val values = node.values.map { it ?: throw outside("isOneOf with a null among the values") }
        val array: Any = when {
            member.kind == MemberKind.STRING -> Array(values.size) { Values.bound(members.type, member, values[it], serializer) as String }
            member.kind == MemberKind.CAST && boxed(member.type.rawClass) == Int::class.javaObjectType ->
                IntArray(values.size) { Values.bound(members.type, member, values[it], serializer) as Int }
            member.kind == MemberKind.CAST && boxed(member.type.rawClass) == Long::class.javaObjectType ->
                LongArray(values.size) { Values.bound(members.type, member, values[it], serializer) as Long }
            member.kind == MemberKind.CAST && boxed(member.type.rawClass) == Double::class.javaObjectType ->
                DoubleArray(values.size) { Values.bound(members.type, member, values[it], serializer) as Double }
            else -> throw outside("isOneOf on a member that is not a string, an int, a long or a double: ${member.path}")
        }
        return IsOneOf(member, array)
    }

    /** Marten's `ChildCollectionWhereClause.CompileFragment`, for a collection of the document's own. */
    private fun any(node: AnyNode, members: QueryMembers, atDocument: Boolean): Fragment {
        if (!atDocument) throw outside("any(…) inside any(…)")
        val collection = members.find(node.path, "a filter")
        if (collection.kind != MemberKind.CHILD_COLLECTION) {
            if (collection.kind == MemberKind.VALUE_COLLECTION) throw outside("any(…) over a collection of scalars, ${collection.path}: use contains")
            throw wrongKind(members, collection, "is not a collection, so no element of it can be asked for")
        }
        val filter = node.filter ?: return CollectionIsNotEmpty(collection)
        val inner = compile(filter, members.elements(collection), false)

        // TryBuildInlineFragment: an equality, or an AND of equalities, is one containment
        if (inner is CollectionAware && inner.supportsContainment) return containment(collection, listOf(inner))
        if (inner is Compound && inner.separator.isAnd && inner.children.all { it is CollectionAware && it.supportsContainment })
            return containment(collection, inner.children.map { it as CollectionAware })

        // tryBuildOrOfContainment: an OR whose every branch is an equality or an AND of equalities
        if (inner is Compound && !inner.separator.isAnd) {
            val branches = ArrayList<Fragment>(inner.children.size)
            for (child in inner.children) {
                when {
                    child is CollectionAware && child.supportsContainment -> branches.add(containment(collection, listOf(child)))
                    child is Compound && child.separator.isAnd && child.children.isNotEmpty() &&
                        child.children.all { it is CollectionAware && it.supportsContainment } ->
                        branches.add(containment(collection, child.children.map { it as CollectionAware }))
                    else -> { branches.clear(); break }
                }
            }
            if (branches.isNotEmpty()) return Compound(Compound.Separator.OR_PARAMS, branches)
        }

        if (JsonPathExists.canRender(inner)) {
            val jsonPath = JsonPathExists(collection, inner, serializer)
            // tryBuildContainmentPrefilter: the equalities of a mixed AND also go out as a containment, for a GIN index
            if (inner is Compound && inner.separator.isAnd) {
                val eligible = inner.children.filter { it is CollectionAware && it.supportsContainment }
                if (eligible.isNotEmpty())
                    return Compound(Compound.Separator.AND_PARAMS, listOf(containment(collection, eligible.map { it as CollectionAware }), jsonPath))
            }
            return jsonPath
        }

        // the collection's ExplodedElementSource
        val source = SqlText().append("select elem.value as data from jsonb_array_elements(")
            .appendFragment(stored.cast(collection.rawLocator, "jsonb")).append(") as elem")
        return ExistsInCollection(source.toString(), inner)
    }

    private fun containment(collection: QueryMember, parts: List<CollectionAware>): Containment {
        val element = LinkedHashMap<String, Any?>()
        for (part in parts) part.placeInto(element)
        return Containment(collection.jsonLocator, element, true, serializer)
    }

    private fun wrongKind(members: QueryMembers, member: QueryMember, why: String): IllegalArgumentException =
        IllegalArgumentException("${members.type.name}.${member.path} $why")

    private fun wrongValue(members: QueryMembers, member: QueryMember, value: Any, holds: String): IllegalArgumentException =
        IllegalArgumentException("${members.type.name}.${member.path} $holds, and the value handed over is a ${value.javaClass.name}")

    private fun outside(shape: String): UnsupportedOperationException =
        UnsupportedOperationException("Outside the query spike's slice (docs/spikes/query-dsl/FINDINGS.md): $shape")

    companion object {
        /** The class a value of [type] has as an object: `Integer` for `int`. */
        fun boxed(type: Class<*>): Class<*> = when (type) {
            Int::class.javaPrimitiveType -> Int::class.javaObjectType
            Long::class.javaPrimitiveType -> Long::class.javaObjectType
            Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
            Double::class.javaPrimitiveType -> Double::class.javaObjectType
            Float::class.javaPrimitiveType -> Float::class.javaObjectType
            Short::class.javaPrimitiveType -> Short::class.javaObjectType
            Byte::class.javaPrimitiveType -> Byte::class.javaObjectType
            Char::class.javaPrimitiveType -> Char::class.javaObjectType
            else -> type
        }
    }
}

/** How a caller's value is bound: by the member's kind, as Marten binds it by the member's .NET type. */
internal object Values {
    /**
     * [value] as the parameter a comparison with [member] binds, checked against the member's type. The check is
     * here and not in the compiler for a Kotlin `eq`, `ne` and `isOneOf` on a bare property reference, which take
     * any value (a property reference is covariant in its value type). The message names the types, never the value.
     */
    fun bound(root: Class<*>, member: QueryMember, value: Any, serializer: StoreSerializer): Any {
        val type = FilterCompiler.boxed(member.type.rawClass)
        fun refuse(): Nothing = throw IllegalArgumentException(
            "${root.name}.${member.path} is a ${member.declared.rawClass.simpleName}, and the value it is compared with is a ${value.javaClass.name}")
        return when (member.kind) {
            MemberKind.ID -> serializer.unwrapped(value)?.takeIf { type.isInstance(it) } ?: refuse()
            MemberKind.STRING -> serializer.unwrapped(value) as? String ?: refuse()
            MemberKind.BOOLEAN -> value as? Boolean ?: refuse()
            MemberKind.ENUM_AS_INTEGER, MemberKind.ENUM_AS_STRING ->
                if (value is Enum<*> && member.type.rawClass.isInstance(value)) serializer.storedEnumValue(value) else refuse()
            MemberKind.CAST -> {
                val plain = serializer.unwrapped(value) ?: refuse()
                when {
                    type.isInstance(plain) -> if (plain is Char) plain.toString() else plain
                    // the literal 5 against a long, a double or a decimal member
                    type == Long::class.javaObjectType && (plain is Int || plain is Short || plain is Byte) -> (plain as Number).toLong()
                    type == Double::class.javaObjectType && (plain is Int || plain is Long || plain is Float) -> (plain as Number).toDouble()
                    type == BigDecimal::class.java && (plain is Int || plain is Long) -> BigDecimal.valueOf((plain as Number).toLong())
                    else -> refuse()
                }
            }
            MemberKind.DATE_TIME_OFFSET -> when (value) {
                is OffsetDateTime -> value
                is ZonedDateTime -> value.toOffsetDateTime()
                is Instant -> value.atOffset(ZoneOffset.UTC)
                else -> refuse()
            }
            MemberKind.DATE_TIME -> when (value) {
                is LocalDateTime -> value
                is Instant -> LocalDateTime.ofInstant(value, ZoneOffset.UTC)
                else -> refuse()
            }
            MemberKind.DATE_ONLY -> value as? LocalDate ?: refuse()
            MemberKind.TIME_ONLY -> value as? LocalTime ?: refuse()
            MemberKind.VALUE_COLLECTION, MemberKind.CHILD_COLLECTION, MemberKind.CHILD_DOCUMENT, MemberKind.DICTIONARY ->
                throw IllegalArgumentException("${root.name}.${member.path} is a ${member.kind.name.lowercase().replace('_', ' ')}: it can be tested " +
                    "for null, and a collection asked for an element, but it has no value to compare with")
        }
    }

    /** One bound parameter with its placeholder. */
    fun bind(sql: CommandBuilder, value: Any) {
        when (value) {
            is Int -> sql.appendParameter(value)
            is Long -> sql.appendParameter(value)
            is Boolean -> sql.appendParameter(value)
            is UUID -> sql.appendParameter(value)
            is String -> sql.appendParameter(value)
            else -> {
                sql.bindObject(value)
                sql.append("?")
            }
        }
    }

    /** Marten's `JsonPathExistsFilter.isSafeValue`: a date does not compare reliably in a JSONPath. */
    fun isSafeForJsonPath(value: Any): Boolean =
        value !is Instant && value !is LocalDateTime && value !is OffsetDateTime && value !is ZonedDateTime
}

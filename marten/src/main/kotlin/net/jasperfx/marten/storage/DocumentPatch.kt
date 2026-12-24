package net.jasperfx.marten.storage

import net.jasperfx.documents.PatchExpression
import net.jasperfx.documents.RemoveAction
import net.jasperfx.marten.MemberKind
import net.jasperfx.marten.MemberPath
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.StorageOperation
import java.math.BigInteger

/**
 * A patch queued on a session (#39): the expression the caller adds actions to, and the operation that applies them
 * in one statement. Marten's `PatchExpression<T>` and `PatchOperation` in one object, as the first creates and
 * queues the second.
 */
internal interface DocumentPatch<T : Any> : PatchExpression<T>, StorageOperation {
    /** The type the patch was asked for, for the order of a session's writes (#42). */
    val patchedType: Class<T>

    /** True until an action is added: a session leaves an empty patch out of its save (marten#6361). */
    val isEmpty: Boolean
}

/**
 * The actions of a patch, each written as Marten's `PatchExpression<T>` writes it: one JSON object of the array that
 * `mt_jsonb_patch` takes, with Marten's `type` names and keys.
 *
 * A member path is resolved against [documentType] by the store's serializer when the action is added, so the stored
 * names follow the serializer's casing and annotations, and a path the type rules out is refused there with an
 * [IllegalArgumentException] and never reaches the database. The checks stand where the C# compiler stands for
 * Marten's member expressions. A value is serialized by the store's serializer when the action is added, as the
 * runtime class it is; it is not checked against the type of the member.
 */
internal abstract class PatchActions<T : Any>(
    /** The type the patch was asked for: a sub-class of a hierarchy names its own members. */
    protected val documentType: Class<T>,
    private val serializer: StoreSerializer,
) : PatchExpression<T> {
    private val actions = ArrayList<String>(4)

    /**
     * The stored paths the actions change, for the duplicated fields that must follow (#42): Marten's
     * `collectModifiedPaths`, every action's path, the destinations of a `duplicate` and the new name of a `rename`.
     */
    protected val modifiedPaths: MutableSet<String> = LinkedHashSet(4)

    val isEmpty: Boolean get() = actions.isEmpty()

    /** The actions as the one `jsonb` array `mt_jsonb_patch` takes. */
    protected fun patchSet(): String {
        val out = StringBuilder(64)
        out.append('[')
        for (i in actions.indices) {
            if (i > 0) out.append(',')
            out.append(actions[i])
        }
        return out.append(']').toString()
    }

    private fun path(path: String): MemberPath = serializer.memberPath(documentType, path)

    private fun refuse(path: String, reason: String): Nothing =
        throw IllegalArgumentException("'$path' of ${documentType.name}: $reason")

    /** The path of a collection: what `append`, `insert` and `remove` of an element take. */
    private fun collection(path: String, action: String): String {
        val member = path(path)
        if (member.kind != MemberKind.COLLECTION && member.kind != MemberKind.UNKNOWN) refuse(path,
            "$action takes a collection or an array, and this member is a ${member.typeName}")
        return member.stored
    }

    /** The path of a map: what the forms that take a key take. */
    private fun map(path: String, action: String): String {
        val member = path(path)
        if (member.kind != MemberKind.MAP && member.kind != MemberKind.UNKNOWN) refuse(path,
            "$action with a key takes a map, and this member is a ${member.typeName}")
        return member.stored
    }

    private fun name(name: String): String {
        if (name.isEmpty()) throw IllegalArgumentException("The stored name of a member of ${documentType.name} is empty")
        return name
    }

    /** One action: its `type`, its `path`, then whatever [more] writes, each `,"key":value`. */
    private fun add(type: String, storedPath: String, more: (StringBuilder.() -> Unit)? = null): PatchExpression<T> {
        val out = StringBuilder(48)
        out.append("{\"type\":\"").append(type).append("\",\"path\":").append(serializer.toJson(storedPath))
        if (more != null) out.more()
        actions.add(out.append('}').toString())
        modifiedPaths.add(storedPath)
        return this
    }

    private fun StringBuilder.value(value: Any?) { append(",\"value\":").append(serializer.toJson(value)) }

    override fun set(path: String, value: Any?): PatchExpression<T> = add("set", path(path).stored) { value(value) }

    override fun setByName(name: String, value: Any?): PatchExpression<T> = add("set", name(name)) { value(value) }

    override fun setByName(name: String, parentPath: String, value: Any?): PatchExpression<T> =
        add("set", path(parentPath).stored + "." + name(name)) { value(value) }

    override fun duplicate(path: String, vararg destinations: String): PatchExpression<T> {
        if (destinations.isEmpty()) throw IllegalArgumentException("At least one destination must be given")
        val targets = arrayOfNulls<String>(destinations.size)
        for (i in destinations.indices) targets[i] = path(destinations[i]).stored
        for (target in targets) modifiedPaths.add(target!!)
        return add("duplicate", path(path).stored) { append(",\"targets\":").append(serializer.toJson(targets)) }
    }

    override fun increment(path: String): PatchExpression<T> = increment(path, 1)

    override fun increment(path: String, increment: Number): PatchExpression<T> {
        val member = path(path)
        val whole = increment is Int || increment is Long || increment is Short || increment is Byte || increment is BigInteger
        // Marten's two names for one function call: `increment` for an int or a long member, `increment_float` for the rest
        val type = when (member.kind) {
            MemberKind.WHOLE_NUMBER -> {
                if (!whole) refuse(path, "a whole-number member (${member.typeName}) takes a whole-number increment, and $increment is a ${increment.javaClass.simpleName}")
                "increment"
            }
            MemberKind.NUMBER -> "increment_float"
            MemberKind.UNKNOWN -> if (whole) "increment" else "increment_float"
            else -> refuse(path, "increment takes a number, and this member is a ${member.typeName}")
        }
        return add(type, member.stored) { append(",\"increment\":").append(serializer.toJson(increment)) }
    }

    override fun append(path: String, element: Any?): PatchExpression<T> =
        add("append", collection(path, "append")) { value(element) }

    override fun append(path: String, key: String, element: Any?): PatchExpression<T> =
        add("append_key_value", map(path, "append")) { keyValue(key, element) }

    override fun appendIfNotExists(path: String, element: Any?): PatchExpression<T> =
        add("append_if_not_exists", collection(path, "appendIfNotExists")) { value(element) }

    override fun appendIfNotExists(path: String, key: String, element: Any?): PatchExpression<T> =
        add("append_key_value_if_not_exists", map(path, "appendIfNotExists")) { keyValue(key, element) }

    private fun StringBuilder.keyValue(key: String, element: Any?) {
        append(",\"key_value\":{").append(serializer.toJson(key)).append(':').append(serializer.toJson(element)).append('}')
    }

    override fun insert(path: String, element: Any?): PatchExpression<T> =
        add("insert", collection(path, "insert")) { value(element) }

    override fun insert(path: String, element: Any?, index: Int): PatchExpression<T> =
        add("insert", collection(path, "insert")) { value(element); position(path, index) }

    override fun insertIfNotExists(path: String, element: Any?): PatchExpression<T> =
        add("insert_if_not_exists", collection(path, "insertIfNotExists")) { value(element) }

    override fun insertIfNotExists(path: String, element: Any?, index: Int): PatchExpression<T> =
        add("insert_if_not_exists", collection(path, "insertIfNotExists")) { value(element); position(path, index) }

    private fun StringBuilder.position(path: String, index: Int) {
        if (index < 0) refuse(path, "a position starts at zero, and $index is below it")
        append(",\"index\":").append(index)
    }

    override fun remove(path: String, element: Any?): PatchExpression<T> {
        val member = path(path)
        // Marten's Remove(dictionary, key): the member's type picks the form, as the C# overload does
        if (member.kind == MemberKind.MAP) {
            if (element !is String) refuse(path,
                "this member is a map, so remove takes the key of an entry as it is stored (a String), and was given " +
                    (element?.javaClass?.simpleName ?: "null"))
            return add("remove_key", member.stored) { append(",\"key\":").append(serializer.toJson(element)) }
        }
        return remove(path, element, RemoveAction.REMOVE_FIRST)
    }

    override fun remove(path: String, element: Any?, action: RemoveAction): PatchExpression<T> =
        add("remove", collection(path, "remove")) { value(element); append(",\"action\":").append(action.ordinal) }

    override fun rename(oldName: String, newPath: String): PatchExpression<T> {
        val stored = path(newPath).stored
        val cut = stored.lastIndexOf('.')
        // the stored path of the value today: the new member's parent, then the old name; `to` is the new last name
        val from = if (cut < 0) name(oldName) else stored.substring(0, cut + 1) + name(oldName)
        modifiedPaths.add(stored)
        return add("rename", from) { append(",\"to\":").append(serializer.toJson(stored.substring(cut + 1))) }
    }

    override fun delete(path: String): PatchExpression<T> = add("delete", path(path).stored)

    override fun deleteByName(name: String): PatchExpression<T> = add("delete", name(name))

    override fun deleteByName(name: String, parentPath: String): PatchExpression<T> =
        add("delete", path(parentPath).stored + "." + name(name))
}

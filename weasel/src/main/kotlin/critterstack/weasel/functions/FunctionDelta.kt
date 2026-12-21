package critterstack.weasel.functions

import critterstack.weasel.SqlText
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaObjectDelta
import critterstack.weasel.schema.SchemaPatchDifference

/**
 * The difference between an expected [Function] and the one the database holds: Weasel's `FunctionDelta`.
 *
 * - A function marked [Function.isRemoved]: NONE when it is gone, UPDATE (drop it) when it is there.
 * - Otherwise CREATE when it is missing, UPDATE when the bodies differ after [Canonicalization.canonicizeSql]
 *   (case-insensitive), NONE when they match.
 *
 * An update drops the existing function with every drop statement the catalog reported (each with `cascade`, as
 * Weasel's `WriteDropFunction` does) and creates the expected one, so a changed signature leaves no old overload
 * behind. The rollback recreates what was there.
 */
class FunctionDelta(val expected: Function, val actual: Function?) : SchemaObjectDelta {
    override val schemaObject: Function get() = expected

    override val difference: SchemaPatchDifference = compare(expected, actual)

    override fun writeUpdate(migrator: Migrator, writer: SqlText) {
        if (expected.isRemoved) {
            actual?.let { writeDropFunction(it, writer) }
        } else if (actual == null) {
            expected.writeCreateStatement(migrator, writer)
        } else {
            writeReplaceFunction(migrator, actual, expected, writer)
        }
    }

    override fun writeRollback(migrator: Migrator, writer: SqlText) {
        if (expected.isRemoved) {
            actual?.writeCreateStatement(migrator, writer)
        } else if (actual != null) {
            writeReplaceFunction(migrator, expected, actual, writer)
        } else {
            writeDropFunction(expected, writer)
        }
    }

    override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) {
        actual?.writeCreateStatement(migrator, writer)
    }

    override fun toString(): String = expected.identifier.qualifiedName + " Diff"

    companion object {
        private fun compare(expected: Function, actual: Function?): SchemaPatchDifference {
            if (expected.isRemoved) return if (actual == null) SchemaPatchDifference.NONE else SchemaPatchDifference.UPDATE
            if (actual == null) return SchemaPatchDifference.CREATE
            val same = Canonicalization.canonicizeSql(expected.body()).equals(Canonicalization.canonicizeSql(actual.body()), ignoreCase = true)
            return if (same) SchemaPatchDifference.NONE else SchemaPatchDifference.UPDATE
        }

        /** Weasel's `WriteDropFunction`: each drop statement, with `cascade` unless it already ends with it. */
        @JvmStatic
        fun writeDropFunction(function: Function, writer: SqlText) {
            for (drop in function.dropStatements()) {
                if (drop.endsWith("cascade", ignoreCase = true)) writer.appendFragment(drop)
                else writer.appendFragment(drop.trimEnd(';')).append(" cascade;")
                writer.appendLine()
            }
        }

        /** Weasel's `WriteReplaceFunction`: drop [oldFunction], create [newFunction]. */
        @JvmStatic
        fun writeReplaceFunction(migrator: Migrator, oldFunction: Function, newFunction: Function, writer: SqlText) {
            writeDropFunction(oldFunction, writer)
            newFunction.writeCreateStatement(migrator, writer)
        }
    }
}

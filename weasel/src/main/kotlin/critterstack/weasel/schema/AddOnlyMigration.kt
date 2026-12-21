package critterstack.weasel.schema

import critterstack.weasel.DbObjectName

/**
 * A delta that withheld a DROP because its table only ever adds (`Table.addOnlyMigrations`), so the apply path can say
 * so: Weasel's `ISchemaObjectDeltaWithWithheldDrops` (weasel#629). One entry per object left in place, for example
 * `column total_amount`; empty when nothing was withheld.
 */
interface SchemaObjectDeltaWithWithheldDrops : SchemaObjectDelta {
    val withheldDrops: List<String>
}

/**
 * Narrows the ACTUAL side of a table delta to what the model declares, so an add-only table never produces a DROP
 * for something the model does not know about: Weasel's `AddOnlyMigration` (weasel#629). Filtering when the delta is
 * built, not when it is written, keeps an undeclared object out of `hasChanges()`: a table whose only difference is an
 * undeclared column reports NONE rather than an UPDATE that writes nothing.
 */
object AddOnlyMigration {
    /**
     * The actual items whose name the expected side declares, matched case-insensitively as the table delta pairs
     * them. Each withheld one is described in [withheld] as `<kind> <name>`.
     */
    @JvmStatic
    fun <T> declaredOnly(
        expectedItems: Iterable<T>,
        actualItems: Iterable<T>,
        kind: String,
        withheld: MutableCollection<String>,
        nameOf: (T) -> String,
    ): List<T> {
        val declared = expectedItems.mapTo(HashSet()) { nameOf(it).lowercase() }
        val kept = ArrayList<T>()
        for (actual in actualItems) {
            if (nameOf(actual).lowercase() in declared) kept += actual else withheld += "$kind ${nameOf(actual)}"
        }
        return kept
    }

    /**
     * The warning for a table whose delta withheld drops ([MigrationLogger.withheldDrop]). Weasel's text ends with an
     * EF Core mapping hint (`AllowDrops`); the JVM has no EF Core mapping, so it names the table flag instead.
     */
    @JvmStatic
    fun describe(identifier: DbObjectName, withheld: List<String>): String =
        "Not dropping ${withheld.joinToString(", ")} from $identifier: the table is marked addOnlyMigrations, so a " +
            "migration never removes what the model does not declare. An undeclared object is more likely a gap in a " +
            "model translated from another one than a deliberate removal. Drop it by hand, or clear addOnlyMigrations " +
            "on the table to migrate it away."
}

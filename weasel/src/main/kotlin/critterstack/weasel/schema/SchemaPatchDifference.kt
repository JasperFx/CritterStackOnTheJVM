package critterstack.weasel.schema

/**
 * How an object differs from what is expected: Weasel's `SchemaPatchDifference`. Ordered as Weasel orders it: a
 * migration's difference is its lowest delta's (an invalid delta makes the whole migration invalid).
 */
enum class SchemaPatchDifference(val rank: Int) {
    INVALID(0), UPDATE(1), CREATE(2), NONE(3);
}

/** What a store may change in the database on its own: JasperFx's `AutoCreate`. */
enum class AutoCreate {
    /** Drop and recreate whatever differs. */
    ALL,
    /** Create what is missing and update what can be updated in place. */
    CREATE_OR_UPDATE,
    /** Create what is missing; never change what exists. */
    CREATE_ONLY,
    /** Change nothing. */
    NONE,
}

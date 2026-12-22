package net.jasperfx.weasel.tables

/**
 * The index access method: Weasel's `IndexMethod`. [sql] is the name written after `USING`. [CUSTOM] stands for an
 * access method this enum does not know (an extension's, such as `pgroonga`); its name is
 * [IndexDefinition.customMethod].
 */
enum class IndexMethod(@JvmField val sql: String) {
    BTREE("btree"),
    HASH("hash"),
    GIST("gist"),
    GIN("gin"),
    BRIN("brin"),
    CUSTOM("custom"),
}

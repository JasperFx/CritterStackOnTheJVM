package net.jasperfx.weasel.schema

/**
 * Weasel's `SqlTemplate`: extra SQL written after a table or function is created (grants, ownership), with
 * [Migrator.SCHEMA], [Migrator.FUNCTION] and [Migrator.SIGNATURE] substituted. The template is SQL the developer
 * writes; the substituted names are quoted like `quote_ident` (Weasel substituted the raw names).
 */
class SqlTemplate(val name: String) {
    var tableCreation: String? = null
    var functionCreation: String? = null
}

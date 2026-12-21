package critterstack.weasel.functions

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.schema.SchemaUtils
import critterstack.weasel.schema.SqlTemplate

/** A function's body with its name and drops: Weasel's `FunctionBody`. [body] is SQL written in code. */
class FunctionBody(identifier: DbObjectName, var dropStatements: List<String>, var body: String) {
    var identifier: DbObjectName = SchemaUtils.normalize(identifier)

    /**
     * `ALTER FUNCTION <signature> OWNER TO <owner>;`. The owner is an [Identifier], quoted like `quote_ident`: Weasel
     * spliced it between double quotes by hand, the identifier-quoting class of injection.
     */
    fun toOwnershipCommand(owner: String): String =
        SqlText().append("ALTER FUNCTION ").appendFragment(Function.parseSignature(body)).append(" OWNER TO ")
            .appendIdentifier(Identifier.of(owner)).append(";").toString()

    /** [template] with the schema, function name (both quoted like `quote_ident`) and signature substituted. */
    fun buildTemplate(template: String): String = Function.substitute(template, identifier, Function.parseSignature(body))

    fun writeTemplate(template: SqlTemplate?, writer: SqlText) {
        val text = template?.functionCreation
        if (!text.isNullOrEmpty()) writer.appendFragment(buildTemplate(text)).appendLine()
    }
}

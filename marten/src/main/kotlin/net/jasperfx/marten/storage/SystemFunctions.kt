package net.jasperfx.marten.storage

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.functions.Function
import net.jasperfx.weasel.migrations.FeatureSchemaBase
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject

/**
 * A function whose source is one of Marten's SQL files: Marten's `SystemFunction`. The body is the file with its
 * `{databaseSchema}` hole filled, followed by an empty line as Marten writes it; the drop statement names the argument
 * types Marten registers the function with.
 */
internal object SystemFunction {
    /** [name] in [schema], dropped as `drop function if exists schema.name(args);`. [args] is SQL written in code. */
    fun of(schema: Identifier, name: String, args: String): Function {
        val identifier = DbObjectName(schema, Identifier.of(name))
        val body = SqlResources.render(SqlResources.load(name), SqlHoles().identifier("databaseSchema", schema)) + "\n"
        return Function(identifier, body, listOf(dropStatement(identifier, args)))
    }

    /** `drop function if exists schema.name(args);`. [args] is the argument types, SQL written in code. */
    fun dropStatement(identifier: DbObjectName, args: String): String =
        SqlText().append("drop function if exists ").appendIdentifier(identifier).append("(").appendFragment(args).append(");").toString()
}

/**
 * Marten's `SystemFunctions` feature (`system_functions`): the functions every Marten database carries in the
 * documents schema, whether or not anything uses them yet. They are part of Marten's schema, so a .NET store sharing
 * the database finds them where it expects them.
 */
internal class SystemFunctionsFeature(schema: Identifier, migrator: Migrator) : FeatureSchemaBase("system_functions", migrator) {
    private val functions: List<SchemaObject> = REGISTRATIONS.map { (name, args) -> SystemFunction.of(schema, name, args) }

    override fun schemaObjects(): Iterable<SchemaObject> = functions

    private companion object {
        /** Marten's `StorageFeatures.PostProcessConfiguration`, in its order: the function and its argument types. */
        val REGISTRATIONS: List<Pair<String, String>> = listOf(
            "mt_immutable_timestamp" to "text",
            "mt_immutable_timestamptz" to "text",
            "mt_immutable_time" to "text",
            "mt_immutable_date" to "text",
            "mt_grams_vector" to "text,boolean",
            "mt_grams_query" to "text,boolean",
            "mt_grams_array" to "text,boolean",
            "mt_jsonb_append" to "jsonb,text[],jsonb,boolean,jsonb",
            "mt_jsonb_append_key_value" to "jsonb,text[],jsonb,boolean",
            "mt_jsonb_copy" to "jsonb,text[],text[]",
            "mt_jsonb_duplicate" to "jsonb,text[],jsonb",
            "mt_jsonb_fix_null_parent" to "jsonb,text[]",
            "mt_jsonb_increment" to "jsonb,text[],numeric",
            "mt_jsonb_insert" to "jsonb,text[],jsonb,integer,boolean",
            "mt_jsonb_move" to "jsonb,text[],text",
            "mt_jsonb_path_to_array" to "text,char(1)",
            "mt_jsonb_remove" to "jsonb,text[],jsonb",
            "mt_jsonb_remove_first" to "jsonb,text[],jsonb",
            "mt_jsonb_remove_key" to "jsonb,text[],text",
            "mt_jsonb_patch" to "jsonb,jsonb",
            "mt_safe_unaccent" to "boolean,text",
        )
    }
}

/**
 * Marten's `StorageFeatures` as a feature (`Extended`): the tables, functions and sequences an application registered
 * on the store (`StoreOptions.Builder.addSchemaObject`), migrated with it.
 */
internal class ExtendedObjectsFeature(private val extended: List<SchemaObject>, migrator: Migrator) : FeatureSchemaBase("Extended", migrator) {
    override fun schemaObjects(): Iterable<SchemaObject> = extended
}

/**
 * The table of JasperFx's `DeadLetterEvent` document (`mt_doc_deadletterevent`), which Marten creates in the events
 * schema with every event store, always single-tenanted. Laid out as Marten's `DocumentTable` lays out a document
 * with a Guid id and the default metadata. It becomes an ordinary document mapping when document storage lands
 * (`documents-core`); until then this is the one document table the store knows.
 */
internal class DeadLetterEventFeature(schema: Identifier, migrator: Migrator) : FeatureSchemaBase("deadletterevent", migrator) {
    private val table = DocumentTables.guidIdTable(DbObjectName(schema, Identifier.of("mt_doc_deadletterevent")))

    override fun schemaObjects(): Iterable<SchemaObject> = listOf(table)
}

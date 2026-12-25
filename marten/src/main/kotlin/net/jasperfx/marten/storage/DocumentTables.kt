package net.jasperfx.marten.storage

import net.jasperfx.events.StorageConstants
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.ComputedIndex
import net.jasperfx.marten.DeleteStyle
import net.jasperfx.marten.DocumentForeignKey
import net.jasperfx.marten.DocumentIndex
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.IndexDeclaration
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.MetadataColumn
import net.jasperfx.marten.AmbiguousFullTextIndexException
import net.jasperfx.marten.NgramIndex
import net.jasperfx.marten.UniqueIndexType
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.schema.PostgresqlIdentifier
import net.jasperfx.weasel.tables.ForeignKey
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.tables.indexes.FullTextIndexDefinition

/**
 * Marten's `DocumentTable`: the table of one document type, with Marten 10's names, column order and defaults, so a
 * .NET store can share it (#34, measured by the interop harness's schema parity).
 *
 * | Column | Type | |
 * |---|---|---|
 * | `tenant_id` | `varchar`, default `'*DEFAULT*'` | conjoined tenancy only; it leads the primary key |
 * | `id` | `uuid` or `varchar` | primary key |
 * | `data` | `jsonb`, not null | the document |
 * | `mt_last_modified` | `timestamp with time zone`, default `transaction_timestamp()` | unless switched off |
 * | `mt_version` | `uuid`, not null, a random default | the Guid version; not with numeric revisions, and unless switched off |
 * | `mt_dotnet_type` | `varchar` | the JVM class name here; unless switched off |
 * | `mt_created_at` | `timestamp with time zone`, default `transaction_timestamp()` | opt-in (#37) |
 * | `correlation_id`, `causation_id`, `last_modified_by` | `varchar` | opt-in, each on its own (#37) |
 * | `headers` | `jsonb` | opt-in (#37) |
 * | `mt_version` | `bigint` or `integer`, not null, default 0 | numeric revisions only; Marten puts it after the columns above. `integer` when the revision is held in an `int` member (Marten's `IRevisioned`, marten#4614), `bigint` otherwise |
 * | `mt_doc_type` | `varchar`, default `'BASE'` | a document hierarchy only, with the index `mt_doc_<alias>_idx_mt_doc_type` (#37) |
 * | `mt_deleted` | `boolean`, default `FALSE` | a soft-deleted type only, with the index `mt_doc_<alias>_idx_mt_deleted` (#37) |
 * | `mt_deleted_at` | `timestamp with time zone` | a soft-deleted type only; `softDeletedWithIndex()` adds `mt_doc_<alias>_idx_mt_deleted_at`, over the deleted rows |
 *
 * The order is Marten's (`DocumentTable`). The key is named `pkey_mt_doc_<alias>_<columns>`, weasel's default, and a
 * name over 63 characters ends in a hash of the whole name, as Marten's does (`PostgresqlIdentifier.Shorten`).
 */
/**
 * Finds the mapping a foreign key points at (#42): Marten's `StoreOptions.Storage.MappingFor(referenceType)`. The
 * store's registry answers, so a referenced type that is not a document type yet becomes one, and a ring of types
 * that reference each other is refused.
 */
internal fun interface DocumentReferences {
    fun mappingOf(from: DocumentMapping<*>, referenceType: Class<*>, memberPath: String): DocumentMapping<*>
}

internal object DocumentTables {
    /** Marten's `SchemaConstants.MartenPrefix`: what a named full-text index's name starts with. */
    const val MARTEN_PREFIX = "mt_"
    const val ID = "id"
    const val DATA = "data"
    const val TENANT_ID = "tenant_id"
    const val LAST_MODIFIED = "mt_last_modified"
    const val VERSION = "mt_version"
    const val DOTNET_TYPE = "mt_dotnet_type"
    const val CREATED_AT = "mt_created_at"
    const val CORRELATION_ID = "correlation_id"
    const val CAUSATION_ID = "causation_id"
    const val LAST_MODIFIED_BY = "last_modified_by"
    const val HEADERS = "headers"
    const val DOCUMENT_TYPE = "mt_doc_type"
    const val DELETED = "mt_deleted"
    const val DELETED_AT = "mt_deleted_at"

    /**
     * The table of [mapping] with its indexes (#42). The members an index is declared over are found through
     * [members], the store's: a path that names no member, or a member whose type cannot be indexed, fails here with
     * an [InvalidDocumentException], which is when the store is built for a registered type.
     */
    fun tableFor(mapping: DocumentMapping<*>, members: StoredMembers, references: DocumentReferences): Table {
        val duplicated = DuplicatedFields.resolve(mapping, members)
        val table = columnsOf(mapping, duplicated)
        for (key in foreignKeysFor(mapping, members, duplicated, references)) {
            val name = key.name.value
            val declared = table.foreignKeys.firstOrNull { it.name.value == name }
            if (declared != null) {
                // The same key declared twice (the annotation and the mapping naming one member, or the mapping twice)
                // is one key: Marten 10.7.0 keeps both declarations, writes the constraint twice behind weasel#681's
                // guard, and the table ends with the one constraint, which Marten can then neither check nor migrate
                // (measured by the interop harness). "The same" is the whole definition: the columns, the referenced
                // table and columns, the actions and the name. Anything else is two keys of one name, which Marten
                // cannot check either, and is refused.
                val first = declared.toDDL(table).lines().joinToString(" ") { it.trim() }
                val second = key.toDDL(table).lines().joinToString(" ") { it.trim() }
                if (first == second) continue
                throw InvalidDocumentException(
                    "${mapping.documentType.name} has two different foreign keys named '$name': declared first as [$first] and then as [$second]. " + // sql-gate: an exception's message, not SQL
                        "Declare the key once, with the settings it is to have, " +
                        "or give the second a name of its own with foreignKey(member, type, key -> key.named(\"...\"))")
            }
            table.foreignKeys.add(key)
        }
        for (index in indexesFor(mapping, members, duplicated)) {
            val name = index.name.value
            if (table.hasIndex(name)) throw InvalidDocumentException(
                "${mapping.documentType.name} has two indexes named '$name'. Declare the index once, or give the second a name of its own") // sql-gate: an exception's message, not SQL
            table.indexes.add(index)
        }
        for (ignored in mapping.ignoredIndexes) table.ignoreIndex(ignored)
        return table
    }

    /** The name of the primary key of [mapping]'s table: `pkey_mt_doc_<alias>_<columns>`, shortened as Marten shortens it. */
    fun primaryKeyName(mapping: DocumentMapping<*>): String = columnsOf(mapping).primaryKeyName

    /**
     * The table's columns and key, with the indexes that come with a column: the hierarchy's and the soft delete's.
     * For a mapping that declares no index it is the whole table.
     */
    fun columnsOf(mapping: DocumentMapping<*>, duplicated: List<DuplicatedField> = emptyList()): Table {
        val table = Table(mapping.tableName)
        if (mapping.tenancyStyle == TenancyStyle.CONJOINED) {
            table.addColumn(TENANT_ID, "varchar").defaultValueByString(StorageConstants.DEFAULT_TENANT_ID).asPrimaryKey()
        }
        table.addColumn(ID, mapping.identity.columnType.sqlType).asPrimaryKey()
        table.addColumn(DATA, "jsonb").notNull()
        if (mapping.hasMetadata(MetadataColumn.LAST_MODIFIED)) {
            table.addColumn(LAST_MODIFIED, "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        }
        if (!mapping.useNumericRevisions && mapping.hasMetadata(MetadataColumn.VERSION)) {
            table.addColumn(VERSION, "uuid").notNull().defaultValueByExpression("(md5(random()::text || clock_timestamp()::text)::uuid)")
        }
        if (mapping.hasMetadata(MetadataColumn.DOTNET_TYPE)) table.addColumn(DOTNET_TYPE, "varchar").allowNulls()
        if (mapping.hasMetadata(MetadataColumn.CREATED_AT)) {
            table.addColumn(CREATED_AT, "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        }
        if (mapping.hasMetadata(MetadataColumn.CORRELATION_ID)) table.addColumn(CORRELATION_ID, "varchar").allowNulls()
        if (mapping.hasMetadata(MetadataColumn.CAUSATION_ID)) table.addColumn(CAUSATION_ID, "varchar").allowNulls()
        if (mapping.hasMetadata(MetadataColumn.LAST_MODIFIED_BY)) table.addColumn(LAST_MODIFIED_BY, "varchar").allowNulls()
        if (mapping.hasMetadata(MetadataColumn.HEADERS)) table.addColumn(HEADERS, "jsonb").allowNulls()
        if (mapping.useNumericRevisions) {
            if (mapping.revisionIsInt) table.addColumn(VERSION, "integer").notNull().defaultValue(0)
            else table.addColumn(VERSION, "bigint").notNull().defaultValue(0L)
        }
        // Marten's DocumentTable: the duplicated fields follow the metadata columns, in the order declared
        for (field in duplicated) {
            // Marten 10.7.0 adds the second column, and its table cannot be created
            if (table.hasColumn(field.columnName)) throw InvalidDocumentException(
                "${mapping.documentType.name} cannot have a duplicated field on '${field.member.path}': its column would be '${field.columnName}', " + // sql-gate: an exception's message, not SQL
                    "and the table has a column of that name already. A member that is a column of its own (the id) needs no duplicate")
            table.addColumn(field.toColumn())
        }
        if (mapping.isHierarchy) {
            table.addIndex(indexName(mapping, DOCUMENT_TYPE), DOCUMENT_TYPE)
            table.addColumn(DOCUMENT_TYPE, "varchar").defaultValueByString(DocumentMapping.BASE_ALIAS)
        }
        if (mapping.deleteStyle == DeleteStyle.SOFT_DELETE) {
            table.addColumn(DELETED, "boolean").defaultValueByExpression("FALSE")
            table.addIndex(indexName(mapping, DELETED), DELETED)
            table.addColumn(DELETED_AT, "timestamp with time zone").allowNulls()
            // Marten's AddDeletedAtIndex: the deleted rows by when they were deleted
            if (mapping.deletedAtIndexed) {
                val index = DocumentIndex(mapping.tableName.name.value, listOf(DELETED_AT))
                index.predicate = DELETED
                mapping.deletedAtIndex?.accept(index)
                table.indexes.add(index)
            }
        }
        // Marten's DocumentTable: PostgreSQL would clip a longer name, and two types whose names agree that far would
        // then ask for one key name in one schema
        table.primaryKeyName = PostgresqlIdentifier.shorten("pkey_" + mapping.tableName.name.value + "_" + table.primaryKeyColumns.joinToString("_"))
        return table
    }

    /**
     * The foreign keys declared on [mapping], in the order declared: what Marten's `DocumentMapping.ForeignKeys`
     * holds, after `DocumentTable` has put `tenant_id` first in each key of a conjoined document.
     */
    private fun foreignKeysFor(
        mapping: DocumentMapping<*>,
        members: StoredMembers,
        duplicated: List<DuplicatedField>,
        references: DocumentReferences,
    ): List<ForeignKey> {
        if (mapping.indexDeclarations.none { it is IndexDeclaration.DocumentKey || it is IndexDeclaration.ExternalKey }) return emptyList()
        val type = mapping.documentType
        val table = mapping.tableName.name.value
        val fields = duplicated.associateBy { DuplicatedFields.keyOf(it.member) }
        val out = ArrayList<ForeignKey>()
        for (declaration in mapping.indexDeclarations) {
            when (declaration) {
                is IndexDeclaration.DocumentKey -> {
                    val column = keyColumn(mapping, members, fields, declaration.memberPath)
                    val reference = if (declaration.referenceType == type) mapping else references.mappingOf(mapping, declaration.referenceType, declaration.memberPath)
                    val key = DocumentForeignKey(column, mapping, reference, declaration.conjoinedWhenDeclared ?: (mapping.tenancyStyle == TenancyStyle.CONJOINED))
                    declaration.configureKey?.accept(key)
                    out.add(key)
                }
                is IndexDeclaration.ExternalKey -> {
                    val column = fields.getValue(DuplicatedFields.keyOf(members.find(type, declaration.memberPath, "a foreign key"))).columnName
                    // Marten's name for it; PostgreSQL clips a longer one, and so does the key
                    val key = ForeignKey(table + "_" + column + "_fkey")
                    key.linkedTable = DbObjectName(
                        declaration.schemaName?.let(Identifier::of) ?: mapping.tableName.schema, Identifier.of(declaration.tableName))
                    key.columnNames = listOf(column)
                    key.linkedNames = listOf(declaration.columnName)
                    declaration.configure?.accept(key)
                    out.add(key)
                }
                else -> {}
            }
        }
        // Marten's DocumentTable: tenant_id leads the key of a conjoined document
        for (key in out) (key as? DocumentForeignKey)?.moveTenantIdFirst()
        return out
    }

    /** The column a key to a document type is on: `id` for the id member, else the member's duplicated column. */
    private fun keyColumn(mapping: DocumentMapping<*>, members: StoredMembers, fields: Map<String, DuplicatedField>, path: String): String =
        if (DuplicatedFields.isId(mapping, path)) ID
        else fields.getValue(DuplicatedFields.keyOf(members.find(mapping.documentType, path, "a foreign key"))).columnName

    /**
     * The indexes declared on [mapping], in the order declared: what Marten's `DocumentMapping.Indexes` holds once
     * its attributes and its `Schema.For<T>()` calls have run, with Marten's rules for a second declaration.
     */
    private fun indexesFor(mapping: DocumentMapping<*>, members: StoredMembers, duplicated: List<DuplicatedField>): List<IndexDefinition> {
        val type = mapping.documentType
        val table = mapping.tableName.name.value
        val out = ArrayList<IndexDefinition>()
        val fields = duplicated.associateBy { DuplicatedFields.keyOf(it.member) }

        /** The member a computed index is over: its column once the member is duplicated, as Marten's query member is its `DuplicatedField`. */
        fun indexed(path: String, purpose: String): StoredMember {
            val member = members.find(type, path, purpose)
            val field = fields[DuplicatedFields.keyOf(member)] ?: return member
            return member.asColumn(field.column.sql)
        }

        // The members duplicated by the declarations read so far. Marten writes the expression of a search index
        // where it is declared, from the member as it is then: a column only when the member was duplicated before.
        val duplicatedSoFar = HashSet<String>()

        /** The member a search index is over, as Marten's `QueryMembers.MemberFor` gives it at the declaration. */
        fun searched(path: String, purpose: String): StoredMember {
            val member = members.find(type, path, purpose)
            val key = DuplicatedFields.keyOf(member)
            val field = fields[key] ?: return member
            return if (key in duplicatedSoFar) member.asColumn(field.column.sql) else member
        }

        /**
         * Marten's `AddFullTextIndexIfDoesNotExist`: a full-text index of that name over the same expression is the
         * one already there, over another expression it is refused (marten#5315), and otherwise the index is added.
         */
        fun fullText(index: FullTextIndexDefinition): FullTextIndexDefinition {
            val name = index.name.value
            val existing = out.firstOrNull { it is FullTextIndexDefinition && it.name.value == name } as FullTextIndexDefinition?
            if (existing == null) {
                out.add(index)
                return index
            }
            if (existing.indexedTsVector != index.indexedTsVector) throw AmbiguousFullTextIndexException(
                "Document type ${type.name} already has a full text index named '$name' over a different expression, and full text index names " + // sql-gate: an exception's message, not SQL
                    "are derived from the table rather than from the members being indexed -- so two indexes over different members collide " +
                    "by construction. Give at least one of them an explicit index name, or combine the members into a single fullTextIndex() call.")
            return existing
        }

        /** Marten's `AddIndex(columns)`: the index over these columns that is there already, or a new one. */
        fun onColumns(columns: List<String>, declared: String): DocumentIndex {
            out.firstOrNull { it is DocumentIndex && it.columns == columns }?.let { return it as DocumentIndex }
            val index = DocumentIndex(table, columns)
            // Marten 10.7.0 adds the second index (index() and then duplicate() of one member), and its migration fails
            val name = index.name.value
            if (out.any { it.name.value.equals(name, ignoreCase = true) }) throw InvalidDocumentException(
                "Document type ${type.name} already has an index named '$name', and $declared makes one of that name over the column. " + // sql-gate: an exception's message, not SQL
                    "A duplicated member is indexed through its column: remove the index() over it, or give that index its own name " +
                    "with index(member, i -> i.named(\"...\"))")
            out.add(index)
            return index
        }
        for (declaration in mapping.indexDeclarations) {
            when (declaration) {
                is IndexDeclaration.Computed -> {
                    val index = ComputedIndex(table, declaration.memberPaths.map { indexed(it, "an index") }, mapping.startIndexesByTenantId)
                    declaration.configure?.accept(index)
                    index.derivedNameTooLong()?.let { throw InvalidDocumentException("${type.name}: $it") }
                    // marten#6019: a second index of the same name is refused where it is declared, not in a migration
                    val name = index.name.value
                    if (out.any { it.name.value.equals(name, ignoreCase = true) }) throw InvalidDocumentException(
                        "Document type ${type.name} already has an index named '$name', so index() over ${index.memberPaths.joinToString(", ")} " + // sql-gate: an exception's message, not SQL
                            "cannot add another one with the same name. Declare the index once, or give a genuinely second index its own name " +
                            "with index(member, i -> i.named(\"...\"))")
                    out.add(index)
                }
                is IndexDeclaration.Duplicate -> {
                    val member = members.find(declaration.subClass ?: type, declaration.memberPath, "a duplicated field")
                    val field = fields.getValue(DuplicatedFields.keyOf(member))
                    duplicatedSoFar.add(DuplicatedFields.keyOf(member))
                    val index = onColumns(listOf(field.columnName), "duplicate(\"${declaration.memberPath}\")")
                    declaration.configure?.accept(index)
                }
                is IndexDeclaration.Unique -> if (declaration.indexType == UniqueIndexType.DUPLICATED_FIELD) {
                    // Marten's AddUniqueIndex over duplicated fields: the index on those columns, made unique, under the name given or the derived one
                    val columns = declaration.memberPaths.map { path ->
                        val key = DuplicatedFields.keyOf(members.find(type, path, "a unique index over duplicated fields"))
                        duplicatedSoFar.add(key)
                        fields.getValue(key).columnName
                    }
                    val index = onColumns(columns, "the unique index over " + declaration.memberPaths.joinToString(", "))
                    if (declaration.indexName != null) index.named(declaration.indexName) else index.useDerivedName()
                    index.method = declaration.method
                    index.isUnique = true
                    index.tenancyScope = declaration.tenancyScope
                } else {
                    val index = ComputedIndex(table, declaration.memberPaths.map { indexed(it, "a unique index") }, mapping.startIndexesByTenantId)
                    index.method = declaration.method
                    declaration.indexName?.let(index::named)
                    index.isUnique = true
                    index.tenancyScope = declaration.tenancyScope
                    index.derivedNameTooLong()?.let { throw InvalidDocumentException("${type.name}: $it") }
                    // Marten's AddUniqueIndex: a unique index of that name is there already, and stays as it is
                    val name = index.name.value
                    if (out.none { it is ComputedIndex && it.name.value == name }) out.add(index)
                }
                is IndexDeclaration.GinData -> {
                    // marten#6017: only the index on the whole document is taken up again, never one on a member of it
                    var index = out.firstOrNull { it is DocumentIndex && it.own == WHOLE_DOCUMENT && (it.mask.isNullOrEmpty() || it.mask == "? jsonb_path_ops") } as DocumentIndex?
                    if (index == null) {
                        index = DocumentIndex(table, WHOLE_DOCUMENT)
                        out.add(index)
                    }
                    index.toGinWithJsonbPathOps()
                    declaration.configure?.accept(index)
                }
                is IndexDeclaration.GinMember -> {
                    val stored = members.storedNames(type, declaration.memberPath, "a GIN index")
                    // Marten 10.7.0 names a duplicated member by its joined names, so its index is over a path no document has
                    if (stored.size > 1 && fields.values.any { it.member.storedNames == stored }) throw InvalidDocumentException(
                        "${type.name} cannot have a GIN index on '${declaration.memberPath}' while that member is a duplicated field: Marten 10.7.0 " + // sql-gate: an exception's message, not SQL
                            "builds this index over data -> '${stored.dropLast(1).joinToString("' -> '")}' -> '${stored.joinToString("")}', a path no stored document has, " + // sql-gate: an exception's message, not SQL
                            "so it would index nothing. Index the duplicated column, or do not duplicate the member")
                    val index = DocumentIndex(table, WHOLE_DOCUMENT)
                    index.method = IndexMethod.GIN
                    // the stored names are the document class's, written as escaped literals; `?` stands for the column
                    val mask = SqlText().append("(?")
                    for (name in stored) mask.append(" -> ").appendEscapedLiteral(name)
                    index.mask = mask.append(") jsonb_path_ops").toString()
                    index.named(table + "_idx_" + stored.joinToString("_").lowercase() + "_gin")
                    declaration.configure?.accept(index)
                    out.add(index)
                }
                // Marten's ForeignKey<TReference> and [ForeignKey]: AddIndex(ColumnNames[0]), then the index callback
                is IndexDeclaration.DocumentKey -> {
                    if (!DuplicatedFields.isId(mapping, declaration.memberPath)) {
                        duplicatedSoFar.add(DuplicatedFields.keyOf(members.find(type, declaration.memberPath, "a foreign key")))
                    }
                    val index = onColumns(listOf(keyColumn(mapping, members, fields, declaration.memberPath)), "foreignKey(\"${declaration.memberPath}\")")
                    declaration.configureIndex?.accept(index)
                }
                // Marten's ForeignKey(expression, schemaName, tableName, columnName): the column and the key, no index
                is IndexDeclaration.ExternalKey -> {
                    duplicatedSoFar.add(DuplicatedFields.keyOf(members.find(type, declaration.memberPath, "a foreign key")))
                }
                is IndexDeclaration.FullText -> {
                    val paths = declaration.memberPaths
                    if (paths == null) {
                        // Marten's AddFullTextIndex(regConfig, configure): the callback first, then the check for the name
                        val index = FullTextIndexDefinition(mapping.tableName, FullTextIndexDefinition.DATA_DOCUMENT_CONFIG, declaration.regConfig, null, MARTEN_PREFIX)
                        declaration.indexName?.let(index::named)
                        declaration.configure?.accept(index)
                        fullText(index)
                    } else {
                        // Marten's FullTextIndexDefinitionFactory: each member's raw locator in parentheses, a space between two
                        val config = SqlText().append("(")
                        paths.forEachIndexed { at, path ->
                            if (at > 0) config.append(" || ' ' || ")
                            config.append("(").appendFragment(searched(path, "a full-text index").rawLocator).append(")")
                        }
                        val index = FullTextIndexDefinition(mapping.tableName, config.append(")").toString(), declaration.regConfig, null, MARTEN_PREFIX)
                        declaration.indexName?.let(index::named)
                        // Marten's FullTextIndex(configure, members): the check for the name first, then the callback on what it kept
                        val kept = fullText(index)
                        declaration.configure?.accept(kept)
                    }
                }
                is IndexDeclaration.WeightedFullText -> {
                    // Marten's WeightedFullTextIndexExpression.BuildTsVectorExpression: the configuration was checked where it was declared
                    val vector = SqlText()
                    declaration.members.forEachIndexed { at, (path, weight) ->
                        if (at > 0) vector.append(" || ")
                        vector.append("setweight(to_tsvector(").appendEscapedLiteral(declaration.regConfig).append(", coalesce(")
                            .appendFragment(searched(path, "a weighted full-text index").rawLocator).append(", '')), ")
                            .appendEscapedLiteral(weight.name).append(")")
                    }
                    val index = FullTextIndexDefinition.forTsVector(mapping.tableName, vector.toString(), declaration.indexName, MARTEN_PREFIX)
                    // no part of the definition, which already holds it: the derived name and the search that finds the index read it
                    index.regConfig = declaration.regConfig
                    fullText(index)
                }
                is IndexDeclaration.Ngram -> {
                    val path = declaration.memberPath
                    // Marten's NgramIndex writes the function under the document's schema, and the member's typed locator
                    val index = NgramIndex(table, mapping.tableName.schema, members.useNGramSearchWithUnaccent,
                        path?.let { searched(it, "an ngram index").typedLocator })
                    // Marten's NgramIndex(configure): the callback first; NgramIndex(configure, member): the check for the name first
                    if (path == null) declaration.configure?.accept(index)
                    val name = index.name.value
                    val kept = out.firstOrNull { it is NgramIndex && it.name.value == name } as NgramIndex? ?: index.also(out::add)
                    if (path != null) declaration.configure?.accept(kept)
                }
                is IndexDeclaration.OnColumn -> {
                    val column = when (declaration.column) {
                        MetadataColumn.LAST_MODIFIED -> LAST_MODIFIED
                        MetadataColumn.CREATED_AT -> CREATED_AT
                        // Marten's AddTenantIdIndex: no index for a type that has no tenant_id
                        MetadataColumn.TENANT_ID -> if (mapping.tenancyStyle == TenancyStyle.CONJOINED) TENANT_ID else continue
                        else -> throw IllegalStateException("No index is declared on " + declaration.column)
                    }
                    val index = DocumentIndex(table, listOf(column))
                    declaration.configure?.accept(index)
                    // declared again (an annotation, then the mapping): the later declaration is the index
                    val earlier = out.indexOfFirst { it is DocumentIndex && it.own == index.own && it.name.value == index.name.value }
                    if (earlier >= 0) out[earlier] = index else out.add(index)
                }
            }
        }
        // A callback may rename a search index after Marten's check for its name: two indexes of one name are refused
        // here, as everywhere on a document table, where Marten's migration would fail on the second
        for (index in out) {
            if (index !is FullTextIndexDefinition && index !is NgramIndex) continue
            val name = index.name.value
            if (out.any { it !== index && it.name.value.equals(name, ignoreCase = true) }) throw InvalidDocumentException(
                "Document type ${type.name} has two indexes named '$name'. Give one of them its own name: " + // sql-gate: an exception's message, not SQL
                    "fullTextIndex(i -> i.named(\"...\")) or ngramIndex(member, i -> i.named(\"...\"))")
        }
        return out
    }

    private val WHOLE_DOCUMENT: List<String> = java.util.List.of(DATA)

    /** Marten's `DocumentIndex` name: `<table>_idx_<column>`. */
    private fun indexName(mapping: DocumentMapping<*>, column: String): String =
        PostgresqlIdentifier.shorten(mapping.tableName.name.value + "_idx_" + column)

    /**
     * A single-tenanted document with a Guid id and Marten 10's default metadata, for a table that has no document
     * type of its own (the dead letter events).
     */
    fun guidIdTable(identifier: DbObjectName): Table {
        val table = Table(identifier)
        table.addColumn(ID, "uuid").asPrimaryKey()
        table.addColumn(DATA, "jsonb").notNull()
        table.addColumn(LAST_MODIFIED, "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        table.addColumn(VERSION, "uuid").notNull().defaultValueByExpression("(md5(random()::text || clock_timestamp()::text)::uuid)")
        table.addColumn(DOTNET_TYPE, "varchar").allowNulls()
        return table
    }
}

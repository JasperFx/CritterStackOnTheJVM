package net.jasperfx.marten

import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.storage.DocumentTables
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.schema.PostgresqlIdentifier
import net.jasperfx.weasel.tables.ForeignKey

/**
 * A foreign key from a document's table to the table of another document type: Marten's `DocumentForeignKey`. Handed
 * to the callback of [DocumentMapping.Builder.foreignKey], which may set [onDelete], [onUpdate] and the name
 * ([named]).
 *
 * The name is `<table>_<column>_fkey`. When both types are stored with conjoined tenancy the key is over
 * `tenant_id` and the column, in that order, and is named `<table>_tenant_id_<column>_fkey`. A name over 63
 * characters ends in a hash of the whole name, as Marten's does (`PostgresqlIdentifier.Shorten`, marten#5672), and a
 * name the application gave is kept as it is.
 *
 * Marten builds the key where it is declared, with the tenancy the document type has at that moment, so
 * [parentConjoined] is the tenancy at the declaration and not the mapping's final one.
 */
class DocumentForeignKey internal constructor(
    columnName: String,
    private val parent: DocumentMapping<*>,
    reference: DocumentMapping<*>,
    parentConjoined: Boolean,
) : ForeignKey(keyName(parent, parentConjoined && reference.tenancyStyle == TenancyStyle.CONJOINED, columnName)) {
    // marten#5672: read back, because the base class takes the quotes off the name it is given
    private val generatedName: String = name.value

    /** The document type whose table the key points at: Marten's `ReferenceDocumentType`. */
    val referenceDocumentType: Class<*> = reference.documentType

    init {
        linkedTable = reference.tableName
        if (parentConjoined && reference.tenancyStyle == TenancyStyle.CONJOINED) {
            columnNames = listOf(columnName, DocumentTables.TENANT_ID)
            linkedNames = listOf(DocumentTables.ID, DocumentTables.TENANT_ID)
        } else {
            columnNames = listOf(columnName)
            linkedNames = listOf(DocumentTables.ID)
        }
    }

    /** True while the name is the one generated here, and not one the application gave: Marten's `HasGeneratedName`. */
    internal val hasGeneratedName: Boolean get() = name.value == generatedName

    /**
     * Marten's `TryMoveTenantIdFirst`, run when the table is built: `tenant_id` leads the key of a conjoined
     * document, and a generated name is generated again from the columns in their new order. A name the application
     * gave stays (marten#5672).
     */
    internal fun moveTenantIdFirst() {
        if (parent.tenancyStyle == TenancyStyle.SINGLE || DocumentTables.TENANT_ID !in columnNames) return
        columnNames = listOf(DocumentTables.TENANT_ID) + columnNames.filter { it != DocumentTables.TENANT_ID }
        linkedNames = listOf(DocumentTables.TENANT_ID) + linkedNames.filter { it != DocumentTables.TENANT_ID }
        if (hasGeneratedName) {
            name = Identifier.of(PostgresqlIdentifier.shorten(parent.tableName.name.value + "_" + columnNames.joinToString("_") + "_fkey"))
        }
    }

    private companion object {
        fun keyName(parent: DocumentMapping<*>, bothConjoined: Boolean, columnName: String): String =
            PostgresqlIdentifier.shorten(parent.tableName.name.value + "_" + columnName + (if (bothConjoined) "_tenant_id" else "") + "_fkey")
    }
}

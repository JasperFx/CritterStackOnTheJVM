package critterstack.weasel.tables

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.Deltas.applyChanges
import critterstack.weasel.tables.Deltas.assertMigrationIsComplete
import critterstack.weasel.tables.Deltas.determine
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `Tables/pk_migration_with_referencing_fks` (weasel#45), in the schema
 * `t6_pk_fk_migration`: a primary key dropped with CASCADE takes the keys that reference it, and the migration puts
 * them back.
 */
class pk_migration_with_referencing_fks {
    companion object {
        const val SCHEMA = "t6_pk_fk_migration"

        @JvmStatic @AfterAll fun drop() = TestSchemas.drop(SCHEMA)
    }

    @BeforeEach fun reset() = TestSchemas.reset(SCHEMA)

    @Disabled("needs the index/partition introspection port: IndexDefinition.parse")
    @Test
    fun can_change_pk_columns_when_fk_references_all_pk_columns() {
        val parent = Table(DbObjectName(SCHEMA, "accounts")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("name", "varchar").notNull()
        }
        val child = Table(DbObjectName(SCHEMA, "transactions")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("account_id", "integer").notNull().foreignKeyTo(parent, "id")
            addColumn("amount", "decimal")
        }
        applyChanges(parent, child)

        // The key becomes (id, name); a unique index on id alone keeps the child's key valid
        val parentV2 = Table(DbObjectName(SCHEMA, "accounts")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("name", "varchar").asPrimaryKey()
            indexes += IndexDefinition("ix_accounts_id").apply { isUnique = true; columns = listOf("id") }
        }
        val childV2 = Table(DbObjectName(SCHEMA, "transactions")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("account_id", "integer").notNull().foreignKeyTo(parentV2, "id")
            addColumn("amount", "decimal")
        }

        assertNotEquals(SchemaPatchDifference.NONE, determine(parentV2, childV2).difference)
        applyChanges(parentV2, childV2)

        assertMigrationIsComplete(parentV2, childV2)
    }

    @Test
    fun can_rename_pk_constraint_with_referencing_fk() {
        fun parent(keyName: String) = Table(DbObjectName(SCHEMA, "parent_rename")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("name", "varchar").notNull()
            primaryKeyName = keyName
        }
        fun child(parent: Table) = Table(DbObjectName(SCHEMA, "child_rename")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("parent_id", "integer").notNull().foreignKeyTo(parent, "id")
        }

        val parent = parent("pk_parent_old")
        applyChanges(parent, child(parent))

        val parentV2 = parent("pk_parent_new")
        val childV2 = child(parentV2)
        applyChanges(parentV2, childV2)

        assertMigrationIsComplete(parentV2, childV2)
    }

    @Test
    fun ddl_output_includes_fk_recreation_after_pk_change() {
        val parent = Table(DbObjectName(SCHEMA, "ddl_parent")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("code", "varchar")
        }
        val child = Table(DbObjectName(SCHEMA, "ddl_child")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("parent_id", "integer").notNull().foreignKeyTo(parent, "id")
        }
        applyChanges(parent, child)

        val parentV2 = Table(DbObjectName(SCHEMA, "ddl_parent")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("code", "varchar").asPrimaryKey()
            indexes += IndexDefinition("ix_ddl_parent_id").apply { isUnique = true; columns = listOf("id") }
        }
        val childV2 = Table(DbObjectName(SCHEMA, "ddl_child")).apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("parent_id", "integer").notNull().foreignKeyTo(parentV2, "id")
        }

        val ddl = SqlText().also { determine(parentV2, childV2).writeAllUpdates(it, PostgresqlMigrator(), AutoCreate.CREATE_OR_UPDATE) }.toString()
        assertTrue(ddl.contains("drop constraint"))
        assertTrue(ddl.contains("PRIMARY KEY"))
        assertTrue(ddl.contains("FOREIGN KEY"))
    }
}

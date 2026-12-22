package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Weasel.Postgresql.Tests `Migrations/migration_files_leave_untouched_schemas_alone` (weasel#706). */
class migration_files_leave_untouched_schemas_alone {
    private val untouchedSchema = "m6_gh706_untouched"
    private val featureSchema = "m6_gh706_feature"
    private val theFile: Path = Files.createTempDirectory("weasel-gh706").resolve("patch.sql")
    private val theDataSource = M6.dataSource()

    @BeforeEach
    fun setUp() {
        M6.dropSchema(untouchedSchema)
        M6.dropSchema(featureSchema)
    }

    @AfterEach
    fun tearDown() {
        M6.dropSchema(untouchedSchema)
        M6.dropSchema(featureSchema)
        Files.deleteIfExists(theFile)
        Files.deleteIfExists(Path.of(SchemaMigration.toDropFileName(theFile.toString())))
        Files.deleteIfExists(theFile.parent)
        theDataSource.close()
    }

    @Test
    fun the_drop_file_only_rolls_back_what_the_patch_changed() {
        val database = TestDatabaseWithTables(AutoCreate.CREATE_OR_UPDATE, "gh706", theDataSource)

        database.feature("Existing").addTable(untouchedSchema, "kept")
        database.applyAllConfiguredChangesToDatabase()
        Db.exec(SqlText().append("insert into ").appendIdentifier(DbObjectName(untouchedSchema, "kept")).append(" (id, name) values (?, 'still here')").toString(), UUID.randomUUID())

        database.feature("New").addTable(featureSchema, "new_table")
        database.writeMigrationFile(theFile)

        val patch = Files.readString(theFile)
        val drop = Files.readString(Path.of(SchemaMigration.toDropFileName(theFile.toString())))

        assertFalse(patch.contains(untouchedSchema))
        assertFalse(drop.lowercase().contains("drop schema"))
        assertFalse(drop.contains(untouchedSchema))

        Db.exec(patch)
        assertTrue(M6.tableExists(featureSchema, "new_table"))

        Db.exec(drop)
        assertFalse(M6.tableExists(featureSchema, "new_table"))
        assertEquals(1, M6.rowCount(DbObjectName(untouchedSchema, "kept")))
    }
}

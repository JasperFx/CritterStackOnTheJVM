package critterstack.weasel.migrations

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SimpleSchemaObjectDelta
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Weasel.Core.Tests `Migrations/script_files_create_their_directory`. The relative directory is relative to the test
 * run's working directory (the repository root), under `build/`.
 */
class script_files_create_their_directory {
    private val root: Path = Files.createTempDirectory("weasel-script-files")
    private val relative: Path = Path.of("build", "weasel-script-files-" + UUID.randomUUID().toString().replace("-", ""))

    @AfterEach
    fun tearDown() {
        for (dir in listOf(root, relative)) {
            if (Files.exists(dir)) Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }

    @Test
    fun a_templated_file_creates_a_relative_directory() {
        val filename = relative.resolve("patch.sql")
        PostgresqlMigrator().writeTemplatedFile(filename) { _, w -> w.append("select 1;").appendLine() }
        assertTrue(Files.exists(filename))
    }

    @Test
    fun a_creation_script_creates_a_relative_directory() {
        val filename = relative.resolve("dump.sql")
        ScriptedDatabase().writeCreationScriptToFile(filename)
        assertTrue(Files.readString(filename).contains("CREATE TABLE"))
    }

    @Test
    fun scripts_by_type_create_a_relative_directory() {
        ScriptedDatabase().writeScriptsByType(relative)
        assertTrue(Files.exists(relative.resolve("things.sql")))
        assertTrue(Files.exists(relative.resolve("all.sql")))
    }

    @Test
    fun a_migration_file_creates_its_directory() {
        val filename = root.resolve("nested").resolve("deeper").resolve("patch.sql")
        val migration = SchemaMigration(listOf(SimpleSchemaObjectDelta(Things(), SchemaPatchDifference.CREATE)))
        PostgresqlMigrator().writeMigrationFile(filename, migration)
        assertTrue(Files.exists(filename))
        assertTrue(Files.exists(Path.of(SchemaMigration.toDropFileName(filename.toString()))))
    }

    @Test
    fun a_creation_script_creates_its_directory() {
        val filename = root.resolve("nested").resolve("deeper").resolve("dump.sql")
        ScriptedDatabase().writeCreationScriptToFile(filename)
        assertTrue(Files.readString(filename).contains("CREATE TABLE"))
    }

    @Test
    fun scripts_by_type_create_their_directory() {
        val directory = root.resolve("nested").resolve("deeper")
        ScriptedDatabase().writeScriptsByType(directory)
        assertTrue(Files.exists(directory.resolve("things.sql")))
        assertTrue(Files.exists(directory.resolve("all.sql")))
    }

    private class Things : SchemaObject {
        override val identifier = DbObjectName("main", "things")
        override fun writeCreateStatement(migrator: Migrator, writer: SqlText) { writer.append("CREATE TABLE things (id INTEGER);").appendLine() }
        override fun writeDropStatement(migrator: Migrator, writer: SqlText) { writer.append("DROP TABLE IF EXISTS things;").appendLine() }
    }
}

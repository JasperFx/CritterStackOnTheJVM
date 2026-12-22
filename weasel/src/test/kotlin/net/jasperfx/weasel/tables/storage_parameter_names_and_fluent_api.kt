package net.jasperfx.weasel.tables

import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.PostgresqlMigrator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.time.Duration

/** Port of Weasel.Postgresql.Tests `Tables/storage_parameter_names_and_fluent_api`. */
class storage_parameter_names_and_fluent_api {
    private fun newTable(): Table = Table("storage_parameter_api.people").apply { addColumn("id", "integer").asPrimaryKey() }

    private fun ddlFor(table: Table): String = SqlText().also { table.writeCreateStatement(PostgresqlMigrator(), it) }.toString()

    @Test
    fun every_constant_is_the_lower_case_reloption_name() {
        val constants = StorageParameterNames::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers) && it.type == String::class.java }
            .map { it.name to it.get(null) as String }

        assertTrue(constants.size >= 21)
        assertTrue(constants.all { it.second == it.second.lowercase() })
        // toast.* parameters live on the TOAST relation and are refused
        assertTrue(constants.none { it.second.startsWith("toast.") })
    }

    @Test
    fun fill_factor_round_trips_through_the_constant() {
        val table = newTable()
        table.fillFactor = 80

        assertEquals(80, table.storageParameters[StorageParameterNames.FILL_FACTOR])
        assertEquals(80, table.fillFactor)
    }

    @Test
    fun with_storage_parameter_normalizes_the_name() {
        val table = newTable().withStorageParameter("FillFactor", 70)

        assertEquals(70, table.storageParameters[StorageParameterNames.FILL_FACTOR])
        assertTrue(ddlFor(table).contains(") WITH (fillfactor = 70);"))
    }

    @Test
    fun with_storage_parameter_removes_on_null() {
        val table = newTable().withFillFactor(70).withFillFactor(null)

        assertEquals(0, table.storageParameters.count)
        assertFalse(ddlFor(table).contains("WITH ("))
    }

    @Test
    fun the_fluent_methods_declare_only_what_was_supplied() {
        val table = newTable().withAutovacuum(vacuumScaleFactor = 0.01, insertScaleFactor = 0.02)

        assertEquals(2, table.storageParameters.count)
        assertTrue(ddlFor(table).contains(") WITH (autovacuum_vacuum_scale_factor = 0.01, autovacuum_vacuum_insert_scale_factor = 0.02);"))
    }

    @Test
    fun the_fluent_methods_compose_and_return_the_table() {
        val table = newTable()
            .withFillFactor(70)
            .withAutovacuum(enabled = true, vacuumThreshold = 1000)
            .withParallelWorkers(4)
            .withStorageParameter(StorageParameterNames.VACUUM_TRUNCATE, false)

        val ddl = ddlFor(table)
        assertTrue(ddl.contains("fillfactor = 70"))
        assertTrue(ddl.contains("autovacuum_enabled = True"))
        assertTrue(ddl.contains("autovacuum_vacuum_threshold = 1000"))
        assertTrue(ddl.contains("parallel_workers = 4"))
        assertTrue(ddl.contains("vacuum_truncate = False"))
    }

    /** Weasel's `Timeout.InfiniteTimeSpan` is a negative duration here. */
    @Test
    fun autovacuum_logging_takes_a_timespan() {
        assertEquals(250, newTable().withAutovacuumLogging(Duration.ofMillis(250))
            .storageParameters[StorageParameterNames.LOG_AUTOVACUUM_MIN_DURATION])

        assertEquals(-1, newTable().withAutovacuumLogging(Duration.ofMillis(-1))
            .storageParameters[StorageParameterNames.LOG_AUTOVACUUM_MIN_DURATION])

        assertEquals(0, newTable().withAutovacuumLogging(Duration.ZERO)
            .storageParameters[StorageParameterNames.LOG_AUTOVACUUM_MIN_DURATION])
    }

    @Test
    fun two_spellings_of_one_parameter_are_refused_rather_than_duplicated() {
        val table = newTable()
        table.storageParameters["FILLFACTOR"] = 90
        table.storageParameters["fillfactor"] = 70

        val exception = assertThrows(IllegalStateException::class.java) { ddlFor(table) }
        assertTrue(exception.message!!.contains("more than once"))
        assertTrue(exception.message!!.contains("StorageParameterNames"))
    }
}

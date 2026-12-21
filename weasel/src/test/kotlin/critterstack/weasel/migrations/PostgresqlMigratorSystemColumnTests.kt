package critterstack.weasel.migrations

import critterstack.weasel.schema.PostgresqlMigrator
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Weasel.Postgresql.Tests `PostgresqlMigratorSystemColumnTests` (weasel#290). */
class PostgresqlMigratorSystemColumnTests {
    private val theMigrator = PostgresqlMigrator()

    @ParameterizedTest
    @ValueSource(strings = ["xmin", "XMIN", "xmax", "cmin", "cmax", "ctid", "tableoid"])
    fun recognizes_postgres_system_columns(columnName: String) = assertTrue(theMigrator.isSystemColumn(columnName))

    @ParameterizedTest
    @ValueSource(strings = ["id", "name", "version", "oid"])
    fun allows_ordinary_user_columns(columnName: String) = assertFalse(theMigrator.isSystemColumn(columnName))
}

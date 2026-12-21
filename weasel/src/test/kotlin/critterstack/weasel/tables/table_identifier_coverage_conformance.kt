package critterstack.weasel.tables

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Core.Tests `table_identifier_coverage_conformance`, the PostgreSQL row. In the port every name is an
 * [critterstack.weasel.Identifier] when it is written, so validation cannot be skipped; these keep the two lists
 * (`allNames`, `localIdentifiers`) complete for the migration's collision checks.
 */
class table_identifier_coverage_conformance {
    private fun fullyDressed(): Table {
        val table = Table("public.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("email", "varchar")
        table.addColumn("state_id", "integer")
        table.primaryKeyName = "pk_people_id"
        table.addIndex("idx_people_email", "email")
        table.addForeignKey("fk_people_state", table.identifier, listOf("state_id"), listOf("id"))
        table.addCheckConstraint("ck_people_email_present", "email is not null")
        return table
    }

    @Test
    fun every_name_the_table_writes_is_reachable_by_validation() {
        val table = fullyDressed()
        val validated = table.allNames().map { it.name.value } + table.localIdentifiers()
        for (name in listOf("people", "id", "email", "state_id", "pk_people_id", "idx_people_email", "fk_people_state", "ck_people_email_present")) {
            assertTrue(validated.any { it.equals(name, ignoreCase = true) }, "never offers $name")
        }
    }

    @Test
    fun all_names_carries_the_table_its_indexes_and_its_foreign_keys() {
        val names = fullyDressed().allNames().map { it.name.value }
        assertTrue("people" in names)
        assertTrue("idx_people_email" in names)
        assertTrue("fk_people_state" in names)
    }

    @Test
    fun local_identifiers_carry_the_names_that_are_not_objects() {
        val locals = fullyDressed().localIdentifiers()
        assertTrue("email" in locals)
        assertTrue("pk_people_id" in locals)
        assertTrue("ck_people_email_present" in locals)
    }

    @Test
    fun a_table_without_a_primary_key_offers_no_primary_key_name() {
        val table = Table("public.people")
        table.addColumn("email", "varchar")
        assertEquals("", table.primaryKeyName)
        assertFalse(table.localIdentifiers().any { it == table.primaryKeyName })
    }
}

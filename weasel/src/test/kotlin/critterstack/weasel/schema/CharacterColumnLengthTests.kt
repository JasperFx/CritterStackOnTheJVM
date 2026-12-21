package critterstack.weasel.schema

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource

/** Port of Weasel.Core.Tests `CharacterColumnLengthTests`. */
class CharacterColumnLengthTests {
    @ParameterizedTest
    @CsvSource(
        "varchar(255), 255",
        "VARCHAR(1000), 1000",
        "nvarchar(50), 50",
        "char(1), 1",
        "varbinary(16), 16",
        "VARCHAR2(500), 500",
        // Oracle spells the semantics out; the number is still the length
        "VARCHAR2(100 CHAR), 100",
        "VARCHAR2(100 BYTE), 100",
        "varchar(max), 2147483647",
    )
    fun reads_the_declared_length(type: String, expected: Int) {
        assertEquals(expected, CharacterColumnLength.tryParse(type))
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = ["varchar", "text", "int(11)", "decimal(18,2)", "datetime(6)", "NUMBER(10)", "timestamp(3) with time zone"])
    fun reads_nothing_from_a_type_whose_size_is_not_a_character_length(type: String?) {
        assertNull(CharacterColumnLength.tryParse(type))
    }

    @Test
    fun a_widened_character_column_differs() {
        assertTrue(CharacterColumnLength.differ("varchar(1000)", "varchar(255)"))
        assertTrue(CharacterColumnLength.differ("VARCHAR2(1000)", "varchar2(500)"))
    }

    @Test
    fun the_same_length_does_not_differ() {
        assertFalse(CharacterColumnLength.differ("varchar(255)", "VARCHAR(255)"))
        assertFalse(CharacterColumnLength.differ("varchar(max)", "VARCHAR(MAX)"))
    }

    @Test
    fun an_unbounded_column_differs_from_a_bounded_one() {
        assertTrue(CharacterColumnLength.differ("varchar(max)", "varchar(500)"))
    }

    /** "Cannot tell" never reports drift. */
    @Test
    fun a_length_on_only_one_side_is_not_a_difference() {
        assertFalse(CharacterColumnLength.differ("varchar", "varchar(255)"))
        assertFalse(CharacterColumnLength.differ("varchar(255)", "varchar"))
    }

    @Test
    fun sizes_that_are_not_character_lengths_are_never_a_difference() {
        assertFalse(CharacterColumnLength.differ("int(11)", "int"))
        assertFalse(CharacterColumnLength.differ("decimal(18,2)", "decimal(10,4)"))
        assertFalse(CharacterColumnLength.differ("datetime(6)", "datetime(3)"))
    }
}

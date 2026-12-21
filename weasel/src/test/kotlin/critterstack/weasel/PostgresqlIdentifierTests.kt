package critterstack.weasel

import critterstack.weasel.schema.PostgresqlIdentifier
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of Weasel.Postgresql.Tests `PostgresqlIdentifierTests`: the hash-suffixed shortening Marten names keys with. */
class PostgresqlIdentifierTests {
    @Test
    fun short_name_is_unchanged() {
        assertEquals("fk_mt_events_stream_id", PostgresqlIdentifier.shorten("fk_mt_events_stream_id"))
    }

    @Test
    fun exactly_at_limit_is_unchanged() {
        val name = "a".repeat(63)
        assertEquals(name, PostgresqlIdentifier.shorten(name))
    }

    @Test
    fun one_over_limit_is_shortened() {
        val name = "a".repeat(64)
        val result = PostgresqlIdentifier.shorten(name)
        assertTrue(result.length <= 63)
        assertNotEquals(name, result)
    }

    @Test
    fun shortened_name_respects_max_length() {
        val name = "fkey_mt_event_tag_bootstrap_token_resource_name_seq_id_is_archived"
        assertTrue(name.length > 63)
        assertTrue(PostgresqlIdentifier.shorten(name).length <= 63)
    }

    @Test
    fun shortening_is_deterministic() {
        val name = "fkey_mt_event_tag_bootstrap_token_resource_name_seq_id_is_archived"
        assertEquals(PostgresqlIdentifier.shorten(name), PostgresqlIdentifier.shorten(name))
    }

    @Test
    fun different_long_names_produce_different_results() {
        assertNotEquals(
            PostgresqlIdentifier.shorten("fkey_mt_event_tag_bootstrap_token_resource_name_seq_id_is_archived"),
            PostgresqlIdentifier.shorten("fkey_mt_event_tag_another_very_long_type_name_here_seq_id_is_archived"),
        )
    }

    @Test
    fun shortened_name_ends_with_hash_suffix() {
        val result = PostgresqlIdentifier.shorten("x".repeat(100))
        assertEquals('_', result[result.length - 5])
        assertTrue(Regex("[0-9a-f]{4}").matches(result.substring(result.length - 4)))
    }

    @Test
    fun custom_max_length_is_respected() {
        assertTrue(PostgresqlIdentifier.shorten("some_identifier_that_is_moderately_long", maxLength = 20).length <= 20)
    }

    @Test
    fun realistic_event_tag_fk_names() {
        for (original in listOf(
            "fkey_mt_event_tag_bootstrap_token_resource_name_seq_id_is_archived",
            "fkey_mt_event_tag_very_long_discriminated_union_type_name_seq_id_is_archived",
            "pk_mt_event_tag_bootstrap_token_resource_name",
            "fk_mt_natural_key_verylongaggregatetypename_stream_tenant_is_archived",
        )) {
            val shortened = PostgresqlIdentifier.shorten(original)
            assertTrue(shortened.length <= 63, "$original shortened to $shortened")
        }
    }

    @Test
    fun empty_and_null_handled_gracefully() {
        assertEquals("", PostgresqlIdentifier.shorten(""))
        assertEquals("a", PostgresqlIdentifier.shorten("a"))
    }

    /**
     * Not in Weasel's class: the exact output, computed with Weasel's algorithm (FNV-1a over UTF-16 code units, low 16
     * bits), so a Marten name and its JVM twin are the same object.
     */
    @Test
    fun the_suffix_is_weasels_fnv1a() {
        val name = "x".repeat(100)
        var hash = 2166136261L
        for (c in name) { hash = hash xor c.code.toLong(); hash = (hash * 16777619L) and 0xFFFFFFFFL }
        val expected = "x".repeat(58) + "_" + String.format("%04x", hash and 0xFFFF)
        assertEquals(expected, PostgresqlIdentifier.shorten(name))
    }
}

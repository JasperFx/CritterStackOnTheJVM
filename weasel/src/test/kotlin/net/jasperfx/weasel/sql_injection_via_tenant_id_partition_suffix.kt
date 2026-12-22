package net.jasperfx.weasel

import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Marten's CoreTests/Partitioning/sql_injection_via_tenant_id_partition_suffix.cs, ported to the layer it exercises
 * here: a per-tenant event sequence named from a hostile tenant id, built through [Identifier] and [DbObjectName].
 * Marten's store-level routes (sharded tenancy, schema apply) come with those features; what they relied on, one
 * identifier staying one identifier through CREATE, DROP, `nextval('…')` and a bare FROM, is pinned here.
 *
 * Not ported: `tenant_id_guard_rejects_ddl_unsafe_values`. Marten added a denylist guard because its sink built
 * quoted names by hand; here the sink quotes, so `"`, `'`, `\`, newlines and `;` are legal and stay inside the name
 * (the round trips below). Only NUL, which PostgreSQL cannot store, is refused, by [Identifier.of].
 */
class sql_injection_via_tenant_id_partition_suffix {
    private val schema = "sqli_seq_p"
    private val payload = "s1\";CREATE/**/TABLE/**/sqli_mk(i/**/int);--"
    private val marker = "sqli_mk"

    private fun sequenceName(tenantId: String) = DbObjectName(Identifier.of(schema), Identifier.of("mt_events_sequence_$tenantId"))
    private fun markerExists() = Db.scalarLong("select count(*) from pg_class where relname = ?", marker) > 0
    private fun sequenceCount(name: String) =
        Db.scalarLong("select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ? and c.relkind = 'S'", schema, name)
    private fun createSequence(tenantId: String) = Db.exec(SqlText().append("create sequence if not exists ").appendIdentifier(sequenceName(tenantId)).toString())

    @BeforeEach
    fun clean() {
        Db.exec("drop table if exists public.sqli_mk; drop schema if exists sqli_seq_p cascade; create schema sqli_seq_p")
    }

    @AfterEach
    fun drop() {
        Db.exec("drop table if exists public.sqli_mk; drop schema if exists sqli_seq_p cascade")
    }

    @Test
    fun ensure_sequences_does_not_execute_injected_sql() {
        createSequence(payload)

        assertFalse(markerExists(), "the payload's CREATE TABLE must never execute: the identifier has to stay one identifier")
        assertEquals(1L, sequenceCount("mt_events_sequence_$payload"), "created under the FULL raw suffix")
        assertEquals(0L, sequenceCount("mt_events_sequence_s1"), "and not the truncated name the injection would produce")
    }

    @Test
    fun schema_apply_of_a_planted_suffix_does_not_execute_injected_sql() {
        // The second-order route: the hostile suffix is stored first, then read back and used to build DDL
        Db.exec("create table sqli_seq_p.mt_tenant_partitions (partition_value text primary key, partition_suffix text)")
        Db.exec("insert into sqli_seq_p.mt_tenant_partitions values (?, ?)", payload, payload)
        val stored = Db.connect().use { c ->
            c.createStatement().use { s -> s.executeQuery("select partition_suffix from sqli_seq_p.mt_tenant_partitions").use { rs -> rs.next(); rs.getString(1) } }
        }

        runCatching { createSequence(stored) }

        assertFalse(markerExists(), "a poisoned stored suffix must not execute injected SQL")
        assertEquals(1L, sequenceCount("mt_events_sequence_$payload"))
    }

    @Test
    fun dropping_a_poisoned_sequence_does_not_execute_injected_sql() {
        createSequence(payload)
        Db.exec("drop table if exists public.sqli_mk")

        Db.exec(SqlText().append("drop sequence if exists ").appendIdentifier(sequenceName(payload)).toString())

        assertFalse(markerExists(), "the DROP path must not execute injected SQL either")
        assertEquals(0L, sequenceCount("mt_events_sequence_$payload"), "and must still drop the sequence")
    }

    @Test
    fun quoted_sequence_name_doubles_embedded_quotes() {
        // As quote_ident: a safe part stays unquoted (Marten's QuotedSequenceName quoted both parts; same object)
        assertEquals("evt.\"mt_events_sequence_a\"\"b\"", DbObjectName(Identifier.of("evt"), Identifier.of("mt_events_sequence_a\"b")).sql)
        assertEquals("evt.\"mt_events_sequence_tenant-a\"", DbObjectName(Identifier.of("evt"), Identifier.of("mt_events_sequence_tenant-a")).sql)
        assertEquals("evt.\"mt_events_sequence_6f1a3c2e-5b1d-4f0a-9c3e-8d7b6a5f4e3c\"",
            DbObjectName(Identifier.of("evt"), Identifier.of("mt_events_sequence_6f1a3c2e-5b1d-4f0a-9c3e-8d7b6a5f4e3c")).sql)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tenant-a", "6f1a3c2e-5b1d-4f0a-9c3e-8d7b6a5f4e3c", "acme_corp", "Tenant.One", "*DEFAULT*"])
    fun tenant_id_guard_accepts_realistic_tenant_ids(tenantId: String) {
        assertEquals("mt_events_sequence_$tenantId", Identifier.of("mt_events_sequence_$tenantId").value)
    }

    @ParameterizedTest
    @ValueSource(strings = ["tenant-a", "6f1a3c2e-5b1d-4f0a-9c3e-8d7b6a5f4e3c", "s1\"; select 1", "s1'; select 1", "s1\\'; select 1", "s1\n; select 1"])
    fun quoted_sequence_name_resolves_in_both_sql_positions(suffix: String) {
        createSequence(suffix)
        val name = sequenceName(suffix)

        // Position 1: inside a single-quoted regclass literal, through the one literal escape hatch
        assertEquals(1L, Db.scalarLong(SqlText().append("select nextval(").appendEscapedLiteral(name.sql).append(")").toString()))
        // Position 2: a bare identifier in a FROM clause
        assertEquals(1L, Db.scalarLong(SqlText().append("select last_value from ").appendIdentifier(name).toString()))
        assertFalse(markerExists())
    }
}

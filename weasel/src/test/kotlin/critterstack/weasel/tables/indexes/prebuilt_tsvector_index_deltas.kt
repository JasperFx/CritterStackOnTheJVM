package critterstack.weasel.tables.indexes

import critterstack.weasel.SqlText
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/Indexes/prebuilt_tsvector_index_deltas.cs (weasel#541) against PostgreSQL: a weighted tsvector
 * index is accepted, reads back as the same index (`::"char"` and all), a changed weight is an update, and the
 * weighting ranks. Through [IndexSeam]. Schema `ip6_fts_tsvector_deltas`.
 */
internal class prebuilt_tsvector_index_deltas : IndexDeltasDetectionContext("ip6_fts_tsvector_deltas", "achievements") {
    private val weighted =
        "setweight(to_tsvector('english', coalesce(data ->> 'Title', '')), 'A') || " +
            "setweight(to_tsvector('english', coalesce(data ->> 'Description', '')), 'C')"

    @Test
    fun a_weighted_tsvector_index_is_accepted_and_round_trips() {
        theTable.indexes.add(FullTextIndexDefinition.forTsVector(theTable.identifier, weighted))

        assertNoDeltasAfterPatching()
    }

    /** A single setweight: a function call, legal unparenthesized too; the wrapping must not break it. */
    @Test
    fun a_single_weighted_member_round_trips() {
        theTable.indexes.add(FullTextIndexDefinition.forTsVector(theTable.identifier, "setweight(to_tsvector('english', coalesce(data ->> 'Title', '')), 'A')"))

        assertNoDeltasAfterPatching()
    }

    @Test
    fun an_already_parenthesized_expression_round_trips() {
        theTable.indexes.add(FullTextIndexDefinition.forTsVector(theTable.identifier, "($weighted)"))

        assertNoDeltasAfterPatching()
    }

    @Test
    fun changing_a_weight_is_detected_as_an_update() {
        theTable.indexes.add(FullTextIndexDefinition.forTsVector(theTable.identifier, weighted))

        createSchemaObjectInDatabase()

        theTable.indexes.clear()
        theTable.indexes.add(FullTextIndexDefinition.forTsVector(theTable.identifier, weighted.replace("'C')", "'B')")))

        assertIndexUpdate("${theTable.identifier.name.value}_idx_fts")
    }

    @Test
    fun the_weighting_ranks_a_title_match_above_a_description_match() {
        theTable.indexes.add(FullTextIndexDefinition.forTsVector(theTable.identifier, weighted))

        createSchemaObjectInDatabase()

        val insert = SqlText().append("insert into ").appendIdentifier(theTable.identifier).append(" (id, data) values (?, ?::jsonb)").toString()
        Db.exec(insert, 1, "{\"Title\": \"ordinary\", \"Description\": \"marmot sighting\"}")
        Db.exec(insert, 2, "{\"Title\": \"marmot\", \"Description\": \"ordinary\"}")

        val indexed = (theTable.indexes[0] as FullTextIndexDefinition).indexedTsVector

        val query = SqlText().append("select id from ").appendIdentifier(theTable.identifier).append(" where ").appendFragment(indexed)
            .append(" @@ plainto_tsquery('english', ?) order by ts_rank(").appendFragment(indexed).append(", plainto_tsquery('english', ?)) desc")
            .toString()
        val ranked = Db.connect().use { c ->
            c.prepareStatement(query).use { ps ->
                ps.setString(1, "marmot")
                ps.setString(2, "marmot")
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getInt(1)) } }
            }
        }

        assertEquals(listOf(2, 1), ranked)
    }
}

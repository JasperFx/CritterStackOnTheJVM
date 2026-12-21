package critterstack.weasel.views

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** Port of Weasel.Core.Tests `ViewSqlNormalizerTests`. The theory rows are the `@MethodSource`s below. */
class ViewSqlNormalizerTests {
    companion object {
        @JvmStatic fun equalOutsideLiterals() = listOf(
            Arguments.of("select id, name from users", "select id,name from users"),
            Arguments.of("select id, name from users", "SELECT ID, NAME FROM USERS"),
            Arguments.of("select id from users", "select id\r\n\tfrom\tusers"),
            Arguments.of("select 1", "select 1;"),
            Arguments.of("select 1", "  select 1 ;;  "),
        )

        @JvmStatic fun differentInsideLiterals() = listOf(
            Arguments.of("where name = 'active'", "where name = 'ACTIVE'"),
            Arguments.of("where name = 'a b'", "where name = 'ab'"),
            Arguments.of("where name = 'a\tb'", "where name = 'ab'"),
            Arguments.of("where name = 'it''s'", "where name = 'IT''S'"),
            Arguments.of("select 'x' as tag", "select 'X' as tag"),
        )

        @JvmStatic fun quoteInComment() = listOf(
            Arguments.of("select id -- don't fold this\nfrom users", "select id -- don't fold this\n  from  users"),
            Arguments.of("select id /* don't */ from users", "select id /* don't */    from users"),
        )

        @JvmStatic fun apostropheInDelimitedIdentifier() = listOf(
            Arguments.of("select total as [Customer's Total] , id from t", "select total as [Customer's Total], id from t"),
            Arguments.of("select \"o'brien\" , id from t", "select \"o'brien\", id from t"),
            Arguments.of("select [a]]b] , id from t", "select [a]]b], id from t"),
            Arguments.of("select \"a\"\"b\" , id from t", "select \"a\"\"b\", id from t"),
            Arguments.of("select `o'brien` , id from t", "select `o'brien`, id from t"),
            Arguments.of("select `a``b` , id from t", "select `a``b`, id from t"),
            Arguments.of("select [Name] from t", "select [name]   from   t"),
        )

        @JvmStatic fun drift() = listOf(
            Arguments.of("select [Customer's Name] from t where s = 'active'", "select [Customer's Name] from t where s = 'ACTIVE'"),
            Arguments.of("select \"o'brien\" from t where s = 'a b'", "select \"o'brien\" from t where s = 'ab'"),
            Arguments.of("select `o'brien` from t where s = 'active'", "select `o'brien` from t where s = 'ACTIVE'"),
        )
    }

    @ParameterizedTest
    @MethodSource("equalOutsideLiterals")
    fun equal_outside_string_literals(left: String, right: String) =
        assertEquals(ViewSqlNormalizer.normalize(right), ViewSqlNormalizer.normalize(left))

    @ParameterizedTest
    @MethodSource("differentInsideLiterals")
    fun different_inside_string_literals(left: String, right: String) =
        assertNotEquals(ViewSqlNormalizer.normalize(right), ViewSqlNormalizer.normalize(left))

    @Test
    fun literal_contents_survive_verbatim() = assertEquals("SELECT'a b'ASTAG", ViewSqlNormalizer.normalize("select 'a b' as tag"))

    @Test
    fun an_escaped_quote_does_not_end_the_literal() = assertEquals("SELECT'it''s a b'", ViewSqlNormalizer.normalize("select 'it''s a b'"))

    @Test
    fun an_unterminated_literal_is_copied_rather_than_folded() = assertEquals("SELECT'a b", ViewSqlNormalizer.normalize("select 'a b"))

    @Test
    fun a_trailing_semicolon_inside_a_literal_is_kept() = assertEquals("SELECT';'", ViewSqlNormalizer.normalize("select ';'"))

    @ParameterizedTest
    @MethodSource("quoteInComment")
    fun a_quote_in_a_comment_does_not_open_a_literal(left: String, right: String) =
        assertEquals(ViewSqlNormalizer.normalize(right), ViewSqlNormalizer.normalize(left))

    @Test
    fun a_comment_does_not_swallow_a_following_literal() =
        assertEquals("SELECT1/*C*/,'a b'", ViewSqlNormalizer.normalize("select 1 /* c */ , 'a b'"))

    @ParameterizedTest
    @MethodSource("apostropheInDelimitedIdentifier")
    fun an_apostrophe_in_a_delimited_identifier_does_not_open_a_literal(left: String, right: String) =
        assertEquals(ViewSqlNormalizer.normalize(right), ViewSqlNormalizer.normalize(left))

    @ParameterizedTest
    @MethodSource("drift")
    fun a_delimited_identifier_does_not_hide_drift_in_a_later_literal(left: String, right: String) =
        assertNotEquals(ViewSqlNormalizer.normalize(right), ViewSqlNormalizer.normalize(left))

    @Test
    fun a_delimited_identifier_is_folded_like_any_text_outside_a_literal() =
        assertEquals("SELECT[CUSTOMER'STOTAL]FROMT", ViewSqlNormalizer.normalize("select [Customer's Total] from t"))

    @Test
    fun a_bracket_inside_a_literal_is_still_literal_text() = assertEquals("SELECT'a [b] c'", ViewSqlNormalizer.normalize("select 'a [b] c'"))

    @Test
    fun an_unterminated_delimited_identifier_is_folded_to_the_end() = assertEquals("SELECT[AB", ViewSqlNormalizer.normalize("select [a b"))

    @Test
    fun empty_sql_normalizes_to_empty() = assertEquals("", ViewSqlNormalizer.normalize(""))
}

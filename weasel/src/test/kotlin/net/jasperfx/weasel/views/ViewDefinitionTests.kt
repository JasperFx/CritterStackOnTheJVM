package net.jasperfx.weasel.views

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** Port of Weasel.Core.Tests `ViewDefinitionTests`, its three nested classes included. */
class ViewDefinitionTests {
    private companion object {
        const val SQL_SERVER_DELIMITERS = "[\""
    }

    @Nested
    inner class the_defect {
        @Test
        fun a_column_alias_is_not_mistaken_for_the_views_own_as() {
            assertEquals(
                "SELECT id, first_name AS given_name FROM dbo.person",
                ViewDefinition.extractBody("CREATE VIEW dbo.v_person\nAS\nSELECT id, first_name AS given_name FROM dbo.person", SQL_SERVER_DELIMITERS),
            )
        }

        @Test
        fun an_as_inside_a_delimited_identifier_is_not_the_separator() {
            assertEquals("SELECT 1 AS one", ViewDefinition.extractBody("CREATE VIEW [dbo].[my as view] AS SELECT 1 AS one", SQL_SERVER_DELIMITERS))
        }

        @Test
        fun an_as_inside_a_leading_comment_is_not_the_separator() {
            assertEquals("SELECT 1", ViewDefinition.extractBody("/* selects x AS y */\nCREATE VIEW dbo.v AS SELECT 1", SQL_SERVER_DELIMITERS))
        }
    }

    @Nested
    inner class guards {
        @Test
        fun the_body_starts_after_the_views_own_as() {
            assertEquals("SELECT id FROM dbo.t", ViewDefinition.extractBody("CREATE VIEW dbo.v AS SELECT id FROM dbo.t", SQL_SERVER_DELIMITERS))
        }

        @Test
        fun an_as_inside_a_declared_column_list_is_not_the_separator() {
            assertEquals(
                "SELECT x AS a, y AS b FROM dbo.t",
                ViewDefinition.extractBody("CREATE VIEW dbo.v (a, b) AS SELECT x AS a, y AS b FROM dbo.t", SQL_SERVER_DELIMITERS),
            )
        }

        @Test
        fun an_as_inside_a_string_literal_is_not_the_separator() {
            assertEquals("SELECT 'x AS y' AS label", ViewDefinition.extractBody("CREATE VIEW dbo.v AS SELECT 'x AS y' AS label", SQL_SERVER_DELIMITERS))
        }

        @Test
        fun a_view_header_carrying_options_still_splits_on_its_own_as() {
            assertEquals(
                "SELECT id FROM dbo.t",
                ViewDefinition.extractBody("CREATE VIEW dbo.v WITH SCHEMABINDING AS SELECT id FROM dbo.t", SQL_SERVER_DELIMITERS),
            )
        }

        @Test
        fun a_word_merely_beginning_with_as_is_not_the_separator() {
            assertEquals("SELECT 1", ViewDefinition.extractBody("CREATE VIEW dbo.assets AS SELECT 1", SQL_SERVER_DELIMITERS))
        }

        @Test
        fun text_with_no_separator_at_all_comes_back_unchanged() {
            assertEquals("SELECT 1", ViewDefinition.extractBody("SELECT 1", SQL_SERVER_DELIMITERS))
        }
    }

    @Nested
    inner class per_dialect_delimiters {
        @Test
        fun sqlite_skips_a_backtick_quoted_name() {
            assertEquals("SELECT 1", ViewDefinition.extractBody("CREATE VIEW `my as view` AS SELECT 1", "\"[`"))
        }

        @Test
        fun a_bracket_is_an_ordinary_character_where_it_does_not_delimit() {
            assertEquals("SELECT a[1] AS first", ViewDefinition.extractBody("CREATE VIEW \"v\" AS SELECT a[1] AS first", "\""))
        }
    }
}

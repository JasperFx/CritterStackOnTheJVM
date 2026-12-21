package critterstack.weasel.functions

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The two `Canonicalization` tests of Weasel.Postgresql.Tests `PostgresqlProviderTests`, which test the body
 * comparison [FunctionDelta] relies on. The rest of that class is .NET type mapping (see the ledger).
 */
class CanonicalizationTests {
    @Test
    fun canonicizesql_supports_tabs_as_whitespace() {
        val noTabsCanonized = Canonicalization.canonicizeSql(
            "\r\nDECLARE\r\n  final_version uuid;\r\nBEGIN\r\nINSERT INTO table(\"data\", \"mt_dotnet_type\", \"id\", \"mt_version\", mt_last_modified) VALUES (doc, docDotNetType, docId, docVersion, transaction_timestamp())\r\n  ON CONFLICT ON CONSTRAINT pk_table\r\n  DO UPDATE SET \"data\" = doc, \"mt_dotnet_type\" = docDotNetType, \"mt_version\" = docVersion, mt_last_modified = transaction_timestamp();\r\n\r\n  SELECT mt_version FROM table into final_version WHERE id = docId;\r\n  RETURN final_version;\r\nEND;\r\n",
        )
        val tabsCanonized = Canonicalization.canonicizeSql(
            "\r\nDECLARE\r\n\tfinal_version uuid;\r\nBEGIN\r\n\tINSERT INTO table(\"data\", \"mt_dotnet_type\", \"id\", \"mt_version\", mt_last_modified)\r\n\tVALUES (doc, docDotNetType, docId, docVersion, transaction_timestamp())\r\n\t\tON CONFLICT ON CONSTRAINT pk_table\r\n\t\t\tDO UPDATE SET \"data\" = doc, \"mt_dotnet_type\" = docDotNetType, \"mt_version\" = docVersion, mt_last_modified = transaction_timestamp();\r\n\r\n\tSELECT mt_version FROM table into final_version WHERE id = docId;\r\n\r\n\tRETURN final_version;\r\nEND;\r\n",
        )
        assertEquals(tabsCanonized, noTabsCanonized)
    }

    @Test
    fun replaces_multiple_spaces_with_new_string() {
        assertEquals("Darth Maroon the First", Canonicalization.replaceMultiSpace("Darth        Maroon the   First", " "))
    }
}

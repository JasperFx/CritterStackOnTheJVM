package net.jasperfx.marten.json

import net.jasperfx.marten.Casing
import net.jasperfx.marten.testing.membertypes.MemberTypeShapes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Member names under the store's casing (#31). The two policies are checked against what System.Text.Json's own
 * `JsonNamingPolicy.CamelCase` and `SnakeCaseLower` answered for each name (the interop console's `naming` command,
 * kept under `marten-10-json/naming.json`; the interop harness checks that the kept answers are current).
 */
class MartenNamingTests {
    private val kept = MemberTypeShapes.keptNaming()["names"].toList()

    @Test
    fun camel_case_is_System_Text_Jsons_policy() {
        assertTrue(kept.size >= 40, "the kept answers are there")
        for (row in kept) assertEquals(row["camelCase"].asString(), MartenNaming.camel(row["name"].asString()), row["name"].asString())
    }

    @Test
    fun snake_case_is_System_Text_Jsons_lower_snake_case_policy() {
        for (row in kept) assertEquals(row["snakeCase"].asString(), MartenNaming.snake(row["name"].asString()), row["name"].asString())
    }

    private fun translate(casing: Casing, name: String): String = MartenNaming.memberName(casing, name)

    @Test
    fun the_default_casing_stores_the_member_name_as_declared() {
        for (name in listOf("taskId", "id", "x", "isActive", "url", "URL", "TaskId", "_private", "écoleName", "", "sha512Hash", "aBTest", "xCoordinate")) {
            assertEquals(name, translate(Casing.DEFAULT, name), name)
        }
    }

    @Test
    fun the_policies_are_applied_to_the_declared_name() {
        // an idiomatic JVM name starts in lower case, and System.Text.Json's camel case leaves such a name alone
        for (name in listOf("taskId", "isActive", "sha512Hash", "aBTest", "xCoordinate", "_private")) {
            assertEquals(name, translate(Casing.CAMEL_CASE, name), name)
        }
        // only a name that starts in upper case changes
        assertEquals("taskId", translate(Casing.CAMEL_CASE, "TaskId"))
        assertEquals("urlValue", translate(Casing.CAMEL_CASE, "URLValue"))

        assertEquals("task_id", translate(Casing.SNAKE_CASE, "taskId"))
        assertEquals("is_active", translate(Casing.SNAKE_CASE, "isActive"))
        assertEquals("sha512_hash", translate(Casing.SNAKE_CASE, "sha512Hash"))
        assertEquals("x_coordinate", translate(Casing.SNAKE_CASE, "xCoordinate"))
    }

    @Test
    fun a_name_whose_second_letter_is_upper_case_differs_from_its_dotnet_twin() {
        // .NET declares ABTest where the JVM declares aBTest, and the policies see a run of upper-case letters there:
        // abTest and ab_test in .NET, aBTest and a_b_test here. Such a member needs @JsonProperty to be shared.
        assertEquals("abTest", MartenNaming.camel("ABTest"))
        assertEquals("ab_test", MartenNaming.snake("ABTest"))
        assertEquals("aBTest", translate(Casing.DEFAULT, "aBTest"))
        assertEquals("aBTest", translate(Casing.CAMEL_CASE, "aBTest"))
        assertEquals("a_b_test", translate(Casing.SNAKE_CASE, "aBTest"))
    }
}

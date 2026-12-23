package net.jasperfx.marten.json

import net.jasperfx.marten.Casing
import net.jasperfx.marten.testing.membertypes.MemberTypeShapes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Member and enum names as Marten stores them (#31). The two policies are checked against what System.Text.Json's
 * own `JsonNamingPolicy.CamelCase` and `SnakeCaseLower` answered for each name (the interop console's `naming`
 * command, kept under `marten-10-json/naming.json`; the interop harness checks that the kept answers are current).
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

    @Test
    fun the_default_casing_stores_the_dotnet_member_name_as_declared() {
        val names = mapOf(
            "taskId" to "TaskId", "id" to "Id", "x" to "X", "isActive" to "IsActive", "url" to "Url", "URL" to "URL",
            "TaskId" to "TaskId", "_private" to "_private", "écoleName" to "ÉcoleName", "" to "", "sha512Hash" to "Sha512Hash",
        )
        for ((jvm, dotnet) in names) assertEquals(dotnet, MartenNaming.pascal(jvm), jvm)
    }

    private fun translate(casing: Casing, name: String): String = MartenNaming.memberName(casing, name)

    @Test
    fun every_casing_names_a_member_from_its_dotnet_twin() {
        // the usual case: the twin differs in its first letter only, and camel case gives the JVM name back
        assertEquals("TaskId", translate(Casing.DEFAULT, "taskId"))
        assertEquals("taskId", translate(Casing.CAMEL_CASE, "taskId"))
        assertEquals("task_id", translate(Casing.SNAKE_CASE, "taskId"))

        // the twin of aBTest is ABTest, and the policies see a run of upper-case letters there
        assertEquals("ABTest", translate(Casing.DEFAULT, "aBTest"))
        assertEquals(MartenNaming.camel("ABTest"), translate(Casing.CAMEL_CASE, "aBTest"))
        assertEquals("abTest", translate(Casing.CAMEL_CASE, "aBTest"))
        assertEquals("ab_test", translate(Casing.SNAKE_CASE, "aBTest"))

        assertEquals("is_active", translate(Casing.SNAKE_CASE, "isActive"))
        assertEquals("sha512_hash", translate(Casing.SNAKE_CASE, "sha512Hash"))
    }

    @Test
    fun an_enum_constant_takes_the_name_of_its_dotnet_twin() {
        val names = mapOf(
            "HIGH" to "High", "IN_PROGRESS" to "InProgress", "ON_HOLD" to "OnHold", "A" to "A", "HTTP_2" to "Http2",
            "X_Y_Z" to "XYZ", "__INIT__" to "Init", "V1" to "V1",
            // a constant that is not in upper case with underscores keeps its letters
            "Red" to "Red", "inProgress" to "InProgress", "Dark_Blue" to "Dark_Blue", "mixed_Case" to "Mixed_Case",
            // nothing to work with
            "_" to "_", "_1" to "_1", "" to "",
        )
        for ((jvm, dotnet) in names) assertEquals(dotnet, MartenNaming.enumName(jvm), jvm)
    }
}

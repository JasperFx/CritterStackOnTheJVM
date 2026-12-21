package critterstack.weasel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The `AppendWithParameters` rows of Weasel.Postgresql.Tests `CommandBuilderTests`, against spike 1's
 * [CommandBuilder] (its own tests are `CommandBuilderTests.kt`). Weasel rewrites each `?` of the template to a named
 * `:pN` and returns the new parameters; here the template keeps its `?` placeholders (pgJDBC numbers them `$1..$n`
 * on the wire) and the caller binds them in order with the typed `bind*` calls. So each test asserts the text and
 * the bound count where Weasel asserts the `:pN` names. The other rows are in the ledger.
 */
class WeaselCommandBuilderTests {
    @Test
    fun append_parameters_with_one_at_the_end() {
        val builder = CommandBuilder()
        builder.append("select data from table where ")
        builder.appendTemplate("foo = ?")
        builder.bindString("a")

        assertEquals("select data from table where foo = ?", builder.sqlText())
        assertEquals(1, builder.parameterCount)
        assertEquals("a", builder.parameterValue(0))
    }

    @Test
    fun append_parameters_with_multiples_at_end() {
        val builder = CommandBuilder()
        builder.append("select data from table where ")
        builder.appendTemplate("foo = ? and bar = ?")
        builder.bindString("a")
        builder.bindLong(2)

        assertEquals("select data from table where foo = ? and bar = ?", builder.sqlText())
        assertEquals(2, builder.parameterCount)
        assertEquals(2L, builder.parameterValue(1))
    }

    @Test
    fun append_parameters_with_multiples_in_the_middle() {
        val builder = CommandBuilder()
        builder.append("select data from table where ")
        builder.appendTemplate("foo = ? and bar = ? order by baz")
        builder.bindString("a")
        builder.bindString("b")

        assertEquals("select data from table where foo = ? and bar = ? order by baz", builder.sqlText())
        assertEquals(2, builder.parameterCount)
    }
}

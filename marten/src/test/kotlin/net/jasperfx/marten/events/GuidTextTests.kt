package net.jasperfx.marten.events

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The texts .NET's `Guid.TryParse` takes and refuses, which decide what an `EventQuery`'s stream filter names (#44).
 * No database.
 */
class GuidTextTests {
    private val id = UUID.fromString("a8e2155a-d222-43f8-9e82-ba79df5acc8b")

    @Test
    fun the_five_forms_of_dotnet_are_read() {
        assertEquals(id, GuidText.tryParse("a8e2155a-d222-43f8-9e82-ba79df5acc8b"))
        assertEquals(id, GuidText.tryParse("a8e2155ad22243f89e82ba79df5acc8b"))
        assertEquals(id, GuidText.tryParse("{a8e2155a-d222-43f8-9e82-ba79df5acc8b}"))
        assertEquals(id, GuidText.tryParse("(a8e2155a-d222-43f8-9e82-ba79df5acc8b)"))
        assertEquals(id, GuidText.tryParse("{0xa8e2155a,0xd222,0x43f8,{0x9e,0x82,0xba,0x79,0xdf,0x5a,0xcc,0x8b}}"))
    }

    @Test
    fun a_text_that_is_no_guid_is_null() {
        for (text in listOf("", " ", "party-1", "1-2-3-4-5", "a8e2155a-d222-43f8-9e82-ba79df5acc8", "{a8e2155ad22243f89e82ba79df5acc8b}")) {
            assertNull(GuidText.tryParse(text), text)
        }
    }

    /**
     * Every text of the table measured on .NET 10 gives what .NET gives: the forms, the white space .NET trims,
     * the `+` and `0x` a group of the hyphenated form may begin with, and what the hexadecimal form lets through.
     */
    @Test
    fun every_measured_text_is_read_as_dotnet_reads_it() {
        val lines = javaClass.getResourceAsStream("/dotnet/guid-try-parse.tsv")!!.bufferedReader().readLines().filter { !it.startsWith("#") }
        assertTrue(lines.size >= 90, "the table has " + lines.size + " lines")

        var guids = 0
        for (line in lines) {
            val cut = line.lastIndexOf('\t')
            val text = unescape(line.substring(0, cut))
            val expected = line.substring(cut + 1).let { if (it == "no") null else UUID.fromString(it) }
            if (expected != null) guids++
            assertEquals(expected, GuidText.tryParse(text), line)
        }
        assertTrue(guids >= 30, "the table has " + guids + " texts that are a Guid")
    }

    /** The escapes of the table: `\xNN`, `\uNNNN`, `\t` and `\n`. */
    private fun unescape(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '\\') { out.append(c); i++; continue }
            when (text[i + 1]) {
                't' -> { out.append('\t'); i += 2 }
                'n' -> { out.append('\n'); i += 2 }
                'x' -> { out.append(text.substring(i + 2, i + 4).toInt(16).toChar()); i += 4 }
                'u' -> { out.append(text.substring(i + 2, i + 6).toInt(16).toChar()); i += 6 }
                else -> throw IllegalArgumentException("an escape the table does not use, in the line " + text)
            }
        }
        return out.toString()
    }
}

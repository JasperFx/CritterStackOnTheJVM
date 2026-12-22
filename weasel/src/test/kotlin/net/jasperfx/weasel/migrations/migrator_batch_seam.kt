package net.jasperfx.weasel.migrations

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Weasel.Core.Tests `migrator_batch_seam`. */
class migrator_batch_seam {
    @Test
    fun the_default_returns_the_whole_text_as_one_batch() {
        val sql = "a;\nGO\nb;"
        assertEquals(listOf(sql), apply_with_retries.FakeMigrator(false).splitIntoBatches(sql))
    }
}

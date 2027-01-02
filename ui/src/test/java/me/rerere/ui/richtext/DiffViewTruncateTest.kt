package me.rerere.ui.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffViewTruncateTest {
    @Test
    fun `truncateDiffLine keeps short lines intact and avoids splitting surrogate pairs`() {
        assertEquals("short line", truncateDiffLine("short line", maxChars = 20))

        // Emoji is a surrogate pair (2 UTF-16 code units). Cutting at index 11 would split it.
        val withEmoji = "0123456789\uD83D\uDE00after"
        val cut = truncateDiffLine(withEmoji, maxChars = 11)
        assertTrue(cut.startsWith("0123456789…"))
        assertFalse(cut.first().isHighSurrogate())
        assertTrue(cut.contains("chars"))
    }
}

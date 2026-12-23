package me.rerere.rikkahub.data.db

import me.rerere.rikkahub.data.db.fts.isOnlyMessageFtsCorrupt
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DatabaseCorruptionGuardTest {
    @Test
    fun `isOnlyMessageFtsCorrupt allows only ok or message_fts inverted index errors`() {
        assertTrue(isOnlyMessageFtsCorrupt(listOf("ok")))
        assertTrue(
            isOnlyMessageFtsCorrupt(
                listOf("malformed inverted index for FTS5 table main.message_fts")
            )
        )
        assertTrue(
            isOnlyMessageFtsCorrupt(
                listOf("ok", "malformed inverted index for FTS5 table main.message_fts")
            )
        )
    }

    @Test
    fun `isOnlyMessageFtsCorrupt rejects empty results and any main database error`() {
        assertFalse(isOnlyMessageFtsCorrupt(emptyList()))
        assertFalse(isOnlyMessageFtsCorrupt(listOf("row 12 missing from index idx_foo")))
        assertFalse(
            isOnlyMessageFtsCorrupt(
                listOf(
                    "malformed inverted index for FTS5 table main.message_fts",
                    "database disk image is malformed",
                )
            )
        )
        assertFalse(
            isOnlyMessageFtsCorrupt(
                listOf("malformed inverted index for FTS5 table main.other_table")
            )
        )
    }
}

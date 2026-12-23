package me.rerere.rikkahub.data.files

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ChatDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class ChatDraftStoreTest {
    private fun withTempStore(
        block: suspend (dir: File, store: ChatDraftStore, deleted: MutableList<String>) -> Unit,
    ) = runBlocking {
        val dir = Files.createTempDirectory("chat-drafts-test").toFile()
        val deleted = mutableListOf<String>()
        val store = ChatDraftStore(dir = dir, deleteFiles = { deleted.addAll(it) })
        try {
            block(dir, store, deleted)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `save load and empty delete round-trip atomically`() = withTempStore { dir, store, _ ->
        val id = Uuid.random()
        val draft = ChatDraft(
            text = "hello draft",
            parts = listOf(UIMessagePart.Image("file:///new.png")),
            editingMessageId = Uuid.random(),
            editingParts = listOf(UIMessagePart.Text("old")),
            editingReasoning = "thinking",
        )

        store.save(id, draft)
        assertTrue(File(dir, "$id.json").exists())
        assertFalse(File(dir, "$id.json.tmp").exists())
        assertEquals(draft, store.load(id))

        store.save(id, ChatDraft())
        assertFalse(File(dir, "$id.json").exists())
        assertNull(store.load(id))
    }

    @Test
    fun `discard deletes only newly added draft attachments and uses current snapshot when provided`() =
        withTempStore { dir, store, deleted ->
            val id = Uuid.random()
            val original = UIMessagePart.Image("file:///original.png")
            val addedOnDisk = UIMessagePart.Image("file:///disk-added.png")
            val addedInMemory = UIMessagePart.Image("file:///mem-added.png")

            store.save(
                id,
                ChatDraft(
                    text = "editing",
                    parts = listOf(original, addedOnDisk),
                    editingMessageId = Uuid.random(),
                    editingParts = listOf(original),
                ),
            )
            val current = ChatDraft(
                text = "editing",
                parts = listOf(original, addedInMemory),
                editingMessageId = Uuid.random(),
                editingParts = listOf(original),
            )

            store.discard(id, current = current)
            assertFalse(File(dir, "$id.json").exists())
            assertEquals(listOf("file:///mem-added.png"), deleted)
        }

    @Test
    fun `pruneUnsaved deletes only stale unpersisted drafts`() = withTempStore { dir, store, deleted ->
        val now = 1_000_000_000L
        val staleUnsaved = Uuid.random()
        val stalePersisted = Uuid.random()
        val freshUnsaved = Uuid.random()

        store.save(staleUnsaved, ChatDraft(parts = listOf(UIMessagePart.Image("file:///stale.png"))))
        store.save(stalePersisted, ChatDraft(text = "persisted"))
        store.save(freshUnsaved, ChatDraft(text = "fresh"))

        File(dir, "$staleUnsaved.json").setLastModified(now - UNSAVED_DRAFT_TTL_MS - 1_000L)
        File(dir, "$stalePersisted.json").setLastModified(now - UNSAVED_DRAFT_TTL_MS - 1_000L)
        File(dir, "$freshUnsaved.json").setLastModified(now - 1_000L)

        store.pruneUnsaved(nowMs = now) { id -> id == stalePersisted }

        assertNull(store.load(staleUnsaved))
        assertNotNull(store.load(stalePersisted))
        assertNotNull(store.load(freshUnsaved))
        assertEquals(listOf("file:///stale.png"), deleted)
    }

    @Test
    fun `corrupt draft json returns null safely`() = withTempStore { dir, store, _ ->
        val id = Uuid.random()
        dir.mkdirs()
        File(dir, "$id.json").writeText("{not valid json")
        assertNull(store.load(id))
    }
}

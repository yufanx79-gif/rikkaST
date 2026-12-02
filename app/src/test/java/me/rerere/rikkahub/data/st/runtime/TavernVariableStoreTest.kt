package me.rerere.rikkahub.data.st.runtime

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TavernVariableStoreTest {

    @Before
    fun setUp() {
        TavernVariableStore.clearForTest()
    }

    @Test
    fun `replaceChat and replaceGlobal record tombstones for removed keys`() {
        val chatId = "chat-tombstone-1"
        TavernVariableStore.replaceChat(
            chatId,
            JsonObject(mapOf("hp" to JsonPrimitive(100), "gold" to JsonPrimitive(50))),
        )
        // JS deleteLocalVariable -> pushChatVars -> replaceChat without "gold"
        TavernVariableStore.replaceChat(
            chatId,
            JsonObject(mapOf("hp" to JsonPrimitive(100))),
        )
        assertTrue("removed chat key must be tombstoned", TavernVariableStore.isDeleted(chatId, "gold"))
        assertFalse("retained chat key must not be tombstoned", TavernVariableStore.isDeleted(chatId, "hp"))

        // Re-setting the key must clear the tombstone
        TavernVariableStore.replaceChat(
            chatId,
            JsonObject(mapOf("hp" to JsonPrimitive(100), "gold" to JsonPrimitive(99))),
        )
        assertFalse("re-added key must clear tombstone", TavernVariableStore.isDeleted(chatId, "gold"))

        // Global scope parity
        TavernVariableStore.replaceGlobal(
            JsonObject(mapOf("theme" to JsonPrimitive("dark"), "lang" to JsonPrimitive("zh"))),
        )
        TavernVariableStore.replaceGlobal(
            JsonObject(mapOf("theme" to JsonPrimitive("dark"))),
        )
        assertTrue("removed global key must be tombstoned", TavernVariableStore.isDeleted(null, "lang"))
    }

    @Test
    fun `macroSet and macroDelete mark chat and global initialized`() {
        val chatId = "chat-macro-init"
        assertFalse(TavernVariableStore.isChatInitialized(chatId))
        TavernVariableStore.macroSet(chatId, "score", "10")
        assertTrue(TavernVariableStore.isChatInitialized(chatId))

        assertFalse(TavernVariableStore.isGlobalInitialized())
        TavernVariableStore.macroSet(null, "g_flag", "1")
        assertTrue(TavernVariableStore.isGlobalInitialized())
    }

    @Test
    fun `cloneChat increments mutationVersion, clears target tombstones, and truncates messageVars`() {
        val src = "chat-clone-src"
        val dst = "chat-clone-dst"
        TavernVariableStore.macroSet(src, "hp", "88")
        TavernVariableStore.replaceMessageVars(
            src,
            JsonArray(
                listOf(
                    JsonArray(listOf(JsonObject(mapOf("floor" to JsonPrimitive(0))))),
                    JsonArray(listOf(JsonObject(mapOf("floor" to JsonPrimitive(1))))),
                    JsonArray(listOf(JsonObject(mapOf("floor" to JsonPrimitive(2))))),
                ),
            ),
        )
        TavernVariableStore.macroDelete(dst, "hp")
        assertTrue(TavernVariableStore.isDeleted(dst, "hp"))

        val beforeVersion = TavernVariableStore.mutationVersion
        TavernVariableStore.cloneChat(src, dst, maxMessageCount = 2)
        assertTrue("cloneChat must bump mutationVersion", TavernVariableStore.mutationVersion > beforeVersion)
        assertFalse("cloneChat must clear stale tombstones on target", TavernVariableStore.isDeleted(dst, "hp"))
        assertEquals("88", TavernVariableStore.macroGet(dst, "hp"))

        val clonedMsgVars = TavernVariableStore.getMessageVars(dst).jsonArray
        assertEquals("messageVars must be truncated to fork depth", 2, clonedMsgVars.size)
        assertEquals("0", clonedMsgVars[0].jsonArray[0].jsonObject["floor"]!!.jsonPrimitive.content)
        assertEquals("1", clonedMsgVars[1].jsonArray[0].jsonObject["floor"]!!.jsonPrimitive.content)
    }

    @Test
    fun `trimMessageVarAt and removeMessageSwipeVarAt keep messageVars aligned`() {
        val chatId = "chat-trim-msgvars"
        TavernVariableStore.replaceMessageVars(
            chatId,
            JsonArray(
                listOf(
                    JsonArray(listOf(JsonObject(mapOf("m" to JsonPrimitive("f0s0"))))),
                    JsonArray(
                        listOf(
                            JsonObject(mapOf("m" to JsonPrimitive("f1s0"))),
                            JsonObject(mapOf("m" to JsonPrimitive("f1s1"))),
                            JsonObject(mapOf("m" to JsonPrimitive("f1s2"))),
                        ),
                    ),
                    JsonArray(listOf(JsonObject(mapOf("m" to JsonPrimitive("f2s0"))))),
                ),
            ),
        )

        // Delete swipe 1 on floor 1
        TavernVariableStore.removeMessageSwipeVarAt(chatId, nodeIndex = 1, swipeIndex = 1)
        val afterSwipeDel = TavernVariableStore.getMessageVars(chatId).jsonArray
        assertEquals(2, afterSwipeDel[1].jsonArray.size)
        assertEquals("f1s0", afterSwipeDel[1].jsonArray[0].jsonObject["m"]!!.jsonPrimitive.content)
        assertEquals("f1s2", afterSwipeDel[1].jsonArray[1].jsonObject["m"]!!.jsonPrimitive.content)

        // Out-of-bounds calls must be safe no-ops
        TavernVariableStore.removeMessageSwipeVarAt(chatId, nodeIndex = 99, swipeIndex = 0)
        TavernVariableStore.removeMessageSwipeVarAt(chatId, nodeIndex = 1, swipeIndex = 99)

        // Delete floor 0
        TavernVariableStore.trimMessageVarAt(chatId, nodeIndex = 0)
        val afterFloorDel = TavernVariableStore.getMessageVars(chatId).jsonArray
        assertEquals(2, afterFloorDel.size)
        assertEquals("f1s0", afterFloorDel[0].jsonArray[0].jsonObject["m"]!!.jsonPrimitive.content)
        assertEquals("f2s0", afterFloorDel[1].jsonArray[0].jsonObject["m"]!!.jsonPrimitive.content)
    }

    @Test
    fun `concurrent writes and file flush never lose data and reload cleanly`() {
        val tmpDir = Files.createTempDirectory("tavern-vars-concurrency").toFile()
        val varsFile = File(tmpDir, "st_runtime/vars.json")
        try {
            TavernVariableStore.initWithFileForTest(varsFile)
            val threadCount = 8
            val writesPerThread = 40
            val chatId = "chat-concurrent"
            val pool = Executors.newFixedThreadPool(threadCount)
            val latch = CountDownLatch(threadCount)

            for (t in 0 until threadCount) {
                pool.submit {
                    try {
                        for (i in 0 until writesPerThread) {
                            TavernVariableStore.macroSet(chatId, "k_${t}_$i", "v_${t}_$i")
                            if (i % 10 == 0) {
                                TavernVariableStore.flushNowBlockingForTest()
                            }
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue("concurrent writers did not finish in time", latch.await(15, TimeUnit.SECONDS))
            pool.shutdownNow()
            TavernVariableStore.flushNowBlockingForTest()
            assertTrue("vars.json must exist on disk", varsFile.exists())

            // Reload from disk into a clean in-memory state
            TavernVariableStore.initWithFileForTest(varsFile)
            assertTrue(TavernVariableStore.isChatInitialized(chatId))
            val reloaded = TavernVariableStore.getChat(chatId)
            assertEquals(threadCount * writesPerThread, reloaded.size)
            for (t in 0 until threadCount) {
                for (i in 0 until writesPerThread) {
                    assertEquals("v_${t}_$i", TavernVariableStore.macroGet(chatId, "k_${t}_$i"))
                }
            }
        } finally {
            TavernVariableStore.clearForTest()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `removeChat persists messageVars cleanup to disk even when chat vars map is empty`() {
        val tmpDir = Files.createTempDirectory("tavern-vars-remove").toFile()
        val varsFile = File(tmpDir, "st_runtime/vars.json")
        try {
            TavernVariableStore.initWithFileForTest(varsFile)
            val chatId = "chat-only-msgvars"
            val msgVars = JsonArray(listOf(JsonArray(listOf(JsonObject(mapOf("turn" to JsonPrimitive(1)))))))
            TavernVariableStore.replaceMessageVars(chatId, msgVars)
            TavernVariableStore.flushNowBlockingForTest()

            TavernVariableStore.removeChat(chatId)
            TavernVariableStore.flushNowBlockingForTest()

            TavernVariableStore.initWithFileForTest(varsFile)
            assertEquals(JsonArray(emptyList()), TavernVariableStore.getMessageVars(chatId))
        } finally {
            TavernVariableStore.clearForTest()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `mutateChat records tombstones for removed keys and clears on re-insert`() {
        val chatId = "chat-mutate-tombstone"
        TavernVariableStore.mutateChat(chatId) {
            it["hp"] = JsonPrimitive(100)
            it["buff"] = JsonPrimitive("shield")
        }
        assertFalse(TavernVariableStore.isDeleted(chatId, "buff"))

        TavernVariableStore.mutateChat(chatId) {
            it.remove("buff")
        }
        assertTrue("mutateChat removal must tombstone key", TavernVariableStore.isDeleted(chatId, "buff"))
        assertFalse(TavernVariableStore.isDeleted(chatId, "hp"))

        TavernVariableStore.mutateChat(chatId) {
            it["buff"] = JsonPrimitive("haste")
        }
        assertFalse("re-inserting key in mutateChat must clear tombstone", TavernVariableStore.isDeleted(chatId, "buff"))
    }

    @Test
    fun `importLegacy does not resurrect deleted vars or deleted chats after cold restart`() {
        val tmpDir = Files.createTempDirectory("tavern-vars-legacy-restart").toFile()
        val varsFile = File(tmpDir, "st_runtime/vars.json")
        try {
            TavernVariableStore.initWithFileForTest(varsFile)
            TavernVariableStore.importLegacy(
                legacyGlobal = mapOf("old_g" to "1", "keep_g" to "2"),
                legacyChats = mapOf("old_chat" to mapOf("hp" to "99")),
            )
            assertEquals("1", TavernVariableStore.macroGet(null, "old_g"))
            assertEquals("99", TavernVariableStore.macroGet("old_chat", "hp"))

            // User deletes global var and deletes entire chat
            TavernVariableStore.macroDelete(null, "old_g")
            TavernVariableStore.removeChat("old_chat")
            TavernVariableStore.flushNowBlockingForTest()

            // Simulate App cold restart calling ensureInitialized + importLegacy with stale Settings snapshot
            TavernVariableStore.initWithFileForTest(varsFile)
            TavernVariableStore.importLegacy(
                legacyGlobal = mapOf("old_g" to "1", "keep_g" to "2"),
                legacyChats = mapOf("old_chat" to mapOf("hp" to "99")),
            )

            assertFalse("deleted global var must not be resurrected", TavernVariableStore.getGlobal().containsKey("old_g"))
            assertEquals("2", TavernVariableStore.macroGet(null, "keep_g"))
            assertTrue("deleted chat must not be resurrected", TavernVariableStore.getChat("old_chat").isEmpty())
            assertTrue("isGlobalInitialized must be true after legacyImported load", TavernVariableStore.isGlobalInitialized())
            assertTrue("isChatInitialized must be true for deleted chat after legacyImported load so callers skip legacy Settings fallback", TavernVariableStore.isChatInitialized("old_chat"))
        } finally {
            TavernVariableStore.clearForTest()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `importLegacy skips when loading pre-patch vars json without legacyImported flag`() {
        val tmpDir = Files.createTempDirectory("tavern-vars-prepatch").toFile()
        val varsFile = File(tmpDir, "st_runtime/vars.json")
        try {
            varsFile.parentFile.mkdirs()
            varsFile.writeText("""{"version":1,"global":{"keep_g":"2"},"chats":{},"scoped":{},"messageVars":{}}""")
            TavernVariableStore.initWithFileForTest(varsFile)
            TavernVariableStore.importLegacy(
                legacyGlobal = mapOf("deleted_g" to "old", "keep_g" to "old"),
                legacyChats = mapOf("deleted_chat" to mapOf("hp" to "50")),
            )
            assertFalse("pre-patch vars.json must not resurrect deleted global var", TavernVariableStore.getGlobal().containsKey("deleted_g"))
            assertTrue("pre-patch vars.json must not resurrect deleted chat", TavernVariableStore.getChat("deleted_chat").isEmpty())
            assertEquals("2", TavernVariableStore.macroGet(null, "keep_g"))
        } finally {
            TavernVariableStore.clearForTest()
            tmpDir.deleteRecursively()
        }
    }
}

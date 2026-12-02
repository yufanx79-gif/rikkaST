package me.rerere.rikkahub.data.st.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TavernJsBridgeDim3Test {

    private lateinit var bridge: TavernRuntimeManager.TavernJsBridge

    @Before
    fun setUp() {
        bridge = TavernRuntimeManager.TavernJsBridge()
        TavernRuntimeManager.conversationBrancher = null
        TavernRuntimeManager.checkpointCreator = null
        TavernRuntimeManager.messageSwipeSelector = null
    }

    @After
    fun tearDown() {
        TavernRuntimeManager.conversationBrancher = null
        TavernRuntimeManager.checkpointCreator = null
        TavernRuntimeManager.messageSwipeSelector = null
    }

    @Test
    fun `selectMessageSwipe rejects negative indices, handles unwired and exception safely`() {
        assertFalse("unwired must return false", bridge.selectMessageSwipe(0, 1))
        var called = false
        TavernRuntimeManager.messageSwipeSelector = { mesIdx, swipeIdx ->
            called = true
            mesIdx == 2 && swipeIdx == 1
        }
        assertFalse("negative messageIndex must be rejected before invoking callback", bridge.selectMessageSwipe(-1, 0))
        assertFalse("negative swipeIndex must be rejected before invoking callback", bridge.selectMessageSwipe(0, -1))
        assertFalse(called)

        assertTrue(bridge.selectMessageSwipe(2, 1))
        assertTrue(called)
        assertFalse(bridge.selectMessageSwipe(2, 3))

        TavernRuntimeManager.messageSwipeSelector = { _, _ -> throw IllegalStateException("boom") }
        assertFalse("callback exception must return false safely", bridge.selectMessageSwipe(0, 0))
    }

    @Test
    fun `createCheckpoint rejects negative index, reports unwired, and escapes exception messages as valid JSON`() {
        val negObj = Json.parseToJsonElement(bridge.createCheckpoint(-1, "save")).jsonObject
        assertFalse(negObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals("invalid message index", negObj["error"]!!.jsonPrimitive.content)

        val unwiredObj = Json.parseToJsonElement(bridge.createCheckpoint(0, "save")).jsonObject
        assertFalse(unwiredObj["ok"]!!.jsonPrimitive.boolean)
        assertTrue(unwiredObj["error"]!!.jsonPrimitive.content.contains("not wired"))

        TavernRuntimeManager.checkpointCreator = { _, _ ->
            throw RuntimeException("bad \"quote\"\nnewline")
        }
        val errObj = Json.parseToJsonElement(bridge.createCheckpoint(0, "save")).jsonObject
        assertFalse(errObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals("bad \"quote\"\nnewline", errObj["error"]!!.jsonPrimitive.content)

        TavernRuntimeManager.checkpointCreator = { idx, title ->
            """{"ok":true,"id":"cp-$idx-$title"}"""
        }
        val okObj = Json.parseToJsonElement(bridge.createCheckpoint(3, "boss")).jsonObject
        assertTrue(okObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals("cp-3-boss", okObj["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `branchConversation rejects negative index and safely escapes exception JSON`() {
        val negObj = Json.parseToJsonElement(bridge.branchConversation(-2, 0, "")).jsonObject
        assertFalse(negObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals("invalid message index", negObj["error"]!!.jsonPrimitive.content)

        TavernRuntimeManager.conversationBrancher = { _, _, _ ->
            throw IllegalArgumentException("err \"with\" quotes\nand newline")
        }
        val errObj = Json.parseToJsonElement(bridge.branchConversation(1, 0, "t")).jsonObject
        assertFalse(errObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals("err \"with\" quotes\nand newline", errObj["error"]!!.jsonPrimitive.content)
    }
}

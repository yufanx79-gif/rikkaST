package me.rerere.rikkahub.data.st.group

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GroupActivationStrategy
import me.rerere.rikkahub.data.model.GroupChat
import me.rerere.rikkahub.data.model.GroupGenerationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * `GroupChatBridgeHandler`（`RikkaBridge.groupChatOp` Kotlin 持久化处理器）真实内存 Store 往返、并发竞态与安全边界测试。
 */
class GroupChatBridgeHandlerTest {

    private class FakeStore(
        var settings: Settings,
        val conversations: MutableMap<Uuid, Conversation> = linkedMapOf(),
        var beforeUpdateHook: (() -> Unit)? = null,
    ) {
        fun createHandler(): GroupChatBridgeHandler = GroupChatBridgeHandler(
            readSettings = { settings },
            updateSettings = { transform ->
                beforeUpdateHook?.invoke()
                settings = transform(settings)
            },
            createConversation = { conv -> conversations[conv.id] = conv },
            deleteConversationById = { id -> conversations.remove(id) != null },
        )
    }

    private fun parse(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    private fun fixture(): Triple<FakeStore, GroupChat, Pair<Assistant, Assistant>> {
        val alice = Assistant(id = Uuid.parse("00000000-0000-0000-0000-0000000000a1"), name = "Alice")
        val bob = Assistant(id = Uuid.parse("00000000-0000-0000-0000-0000000000b2"), name = "Bob")
        val convId = Uuid.parse("00000000-0000-0000-0000-0000000000c1")
        val group = GroupChat(
            id = Uuid.parse("00000000-0000-0000-0000-000000000099"),
            name = "Tavern Party",
            memberIds = listOf(alice.id, bob.id),
            disabledMemberIds = listOf(bob.id),
            speakerWeights = mapOf(alice.id to 2, bob.id to 1),
            conversationId = convId,
            activationStrategy = GroupActivationStrategy.NATURAL,
            generationMode = GroupGenerationMode.APPEND,
            allowSelfResponses = false,
            autoModeDelay = 5,
            autoChatRounds = 5,
        )
        val store = FakeStore(
            settings = Settings(assistants = listOf(alice, bob), groupChats = listOf(group)),
            conversations = linkedMapOf(
                convId to Conversation(id = convId, assistantId = alice.id, messageNodes = emptyList()),
            ),
        )
        return Triple(store, group, alice to bob)
    }

    @Test
    fun `list returns persisted groups in ST-compatible schema`() {
        val (store, group, _) = fixture()
        val handler = store.createHandler()

        val resp = parse(handler.handle("list", "{}"))
        assertTrue(resp["ok"]!!.jsonPrimitive.boolean)
        val groups = resp["groups"]!!.jsonArray
        assertEquals(1, groups.size)
        val g0 = groups[0].jsonObject
        assertEquals(group.id.toString(), g0["id"]!!.jsonPrimitive.content)
        assertEquals("Tavern Party", g0["name"]!!.jsonPrimitive.content)
        assertEquals(0, g0["activation_strategy"]!!.jsonPrimitive.int)
        assertEquals(1, g0["generation_mode"]!!.jsonPrimitive.int)
        assertEquals(group.conversationId.toString(), g0["chat_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `createChat inserts real conversation and persists updated conversationId`() {
        val (store, group, _) = fixture()
        val handler = store.createHandler()

        val resp = parse(handler.handle("createChat", """{"groupId":"${group.id}"}"""))
        assertTrue(resp["ok"]!!.jsonPrimitive.boolean)
        val newChatId = Uuid.parse(resp["chatId"]!!.jsonPrimitive.content)

        // 验证真实持久化的 Conversation 与 Settings.groupChats 均已更新
        assertNotNull(store.conversations[newChatId])
        assertEquals(newChatId, store.settings.groupChats.single().conversationId)
        assertEquals(newChatId.toString(), resp["group"]!!.jsonObject["chat_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `createChat cleans up orphan conversation when group is concurrently deleted`() {
        val (store, group, _) = fixture()
        val initialConvIds = store.conversations.keys.toSet()
        // 模拟 createConversation 之后、updateSettings 之前群聊被并发删除
        store.beforeUpdateHook = {
            store.settings = store.settings.copy(groupChats = emptyList())
        }
        val handler = store.createHandler()

        val resp = parse(handler.handle("createChat", """{"groupId":"${group.id}"}"""))
        assertFalse(resp["ok"]!!.jsonPrimitive.boolean)
        assertEquals("并发删群时必须回滚删除刚创建的孤儿会话", initialConvIds, store.conversations.keys)
    }

    @Test
    fun `edit validates whitelisted fields persists changes and prunes removed disabled members`() {
        val (store, group, pair) = fixture()
        val (alice, _) = pair
        val handler = store.createHandler()

        val payload = """
            {
              "groupId": "${group.id}",
              "patch": {
                "name": "Night Watch",
                "members": ["${alice.id}"],
                "activation_strategy": 3,
                "generation_mode": "APPEND_DISABLED",
                "allow_self_responses": true,
                "auto_mode_delay": 12,
                "auto_chat_rounds": 0
              }
            }
        """.trimIndent()
        val resp = parse(handler.handle("edit", payload))
        assertTrue(resp["ok"]!!.jsonPrimitive.boolean)

        val persisted = store.settings.groupChats.single()
        assertEquals("Night Watch", persisted.name)
        assertEquals(listOf(alice.id), persisted.memberIds)
        assertTrue("被移除的 Bob 必须从 disabledMemberIds 自动清理", persisted.disabledMemberIds.isEmpty())
        assertEquals(setOf(alice.id), persisted.speakerWeights.keys)
        assertEquals(GroupActivationStrategy.POOLED, persisted.activationStrategy)
        assertEquals(GroupGenerationMode.APPEND_DISABLED, persisted.generationMode)
        assertTrue(persisted.allowSelfResponses)
        assertEquals(12, persisted.autoModeDelay)
        assertEquals(0, persisted.autoChatRounds)
    }

    @Test
    fun `edit preserves concurrent updates to unspecified fields without TOCTOU clobbering`() {
        val (store, group, pair) = fixture()
        val (alice, bob) = pair
        // 模拟在进入 updateSettings 之前，UI 线程并发禁言了 Alice 且将延迟改为 18 秒
        store.beforeUpdateHook = {
            store.settings = store.settings.copy(
                groupChats = store.settings.groupChats.map { gc ->
                    if (gc.id == group.id) {
                        gc.copy(disabledMemberIds = listOf(bob.id, alice.id), autoModeDelay = 18)
                    } else gc
                },
            )
        }
        val handler = store.createHandler()

        val resp = parse(handler.handle("edit", """{"groupId":"${group.id}","patch":{"name":"Renamed Only"}}"""))
        assertTrue(resp["ok"]!!.jsonPrimitive.boolean)

        val persisted = store.settings.groupChats.single()
        assertEquals("Renamed Only", persisted.name)
        assertEquals("未在 patch 指定的 disabledMemberIds 必须保留并发最新值", listOf(bob.id, alice.id), persisted.disabledMemberIds)
        assertEquals("未在 patch 指定的 autoModeDelay 必须保留并发最新值", 18, persisted.autoModeDelay)
    }

    @Test
    fun `edit rejects blank name unknown member IDs and out-of-range numbers without mutating store`() {
        val (store, group, _) = fixture()
        val handler = store.createHandler()
        val before = store.settings

        val blankName = parse(handler.handle("edit", """{"groupId":"${group.id}","patch":{"name":"   "}}"""))
        assertFalse(blankName["ok"]!!.jsonPrimitive.boolean)

        val unknownMember = parse(
            handler.handle("edit", """{"groupId":"${group.id}","patch":{"members":["${Uuid.random()}"]}}"""),
        )
        assertFalse(unknownMember["ok"]!!.jsonPrimitive.boolean)

        val invalidUuid = parse(
            handler.handle("edit", """{"groupId":"${group.id}","patch":{"members":["not-a-uuid"]}}"""),
        )
        assertFalse(invalidUuid["ok"]!!.jsonPrimitive.boolean)

        val badDelay = parse(
            handler.handle("edit", """{"groupId":"${group.id}","patch":{"auto_mode_delay":99}}"""),
        )
        assertFalse(badDelay["ok"]!!.jsonPrimitive.boolean)

        val badStrategy = parse(
            handler.handle("edit", """{"groupId":"${group.id}","patch":{"activation_strategy":99}}"""),
        )
        assertFalse(badStrategy["ok"]!!.jsonPrimitive.boolean)

        assertEquals("所有非法请求均不得污染持久化状态", before, store.settings)
    }

    @Test
    fun `delete removes group atomically and deletes latest rebound conversationId`() {
        val (store, group, pair) = fixture()
        val (alice, _) = pair
        val reboundConvId = Uuid.parse("00000000-0000-0000-0000-0000000000c9")
        store.conversations[reboundConvId] = Conversation(id = reboundConvId, assistantId = alice.id, messageNodes = emptyList())
        // 模拟 delete 落库前并发 createChat 换绑了新 conversationId
        store.beforeUpdateHook = {
            store.settings = store.settings.copy(
                groupChats = store.settings.groupChats.map { gc ->
                    if (gc.id == group.id) gc.copy(conversationId = reboundConvId) else gc
                },
            )
        }
        val handler = store.createHandler()

        val resp = parse(handler.handle("delete", """{"groupId":"${group.id}"}"""))
        assertTrue(resp["ok"]!!.jsonPrimitive.boolean)
        assertEquals(group.id.toString(), resp["deletedId"]!!.jsonPrimitive.content)
        assertEquals(listOf(reboundConvId.toString()), resp["deletedChatIds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(store.settings.groupChats.isEmpty())
        assertFalse("必须精准删除最新绑定的会话", store.conversations.containsKey(reboundConvId))
    }

    @Test
    fun `null params unsupported op malformed json and store exceptions fail closed as error json`() {
        val (store, _, _) = fixture()
        val handler = store.createHandler()

        val nullBoth = parse(handler.handle(null, null))
        assertFalse(nullBoth["ok"]!!.jsonPrimitive.boolean)
        assertTrue(nullBoth["error"]!!.jsonPrimitive.content.contains("null"))

        val nullPayloadEdit = parse(handler.handle("edit", null))
        assertFalse(nullPayloadEdit["ok"]!!.jsonPrimitive.boolean)

        val badOp = parse(handler.handle("dropDatabase", "{}"))
        assertFalse(badOp["ok"]!!.jsonPrimitive.boolean)

        val badJson = parse(handler.handle("list", "{not valid json"))
        assertFalse(badJson["ok"]!!.jsonPrimitive.boolean)

        val throwingHandler = GroupChatBridgeHandler(
            readSettings = { throw IllegalStateException("storage offline") },
            updateSettings = {},
            createConversation = {},
            deleteConversationById = { false },
        )
        val failed = parse(throwingHandler.handle("list", "{}"))
        assertFalse(failed["ok"]!!.jsonPrimitive.boolean)
        assertTrue(failed["error"]!!.jsonPrimitive.content.contains("storage offline"))
    }
}

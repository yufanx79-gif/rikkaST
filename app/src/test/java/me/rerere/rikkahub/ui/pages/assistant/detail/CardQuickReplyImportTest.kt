package me.rerere.rikkahub.ui.pages.assistant.detail

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.st.runtime.buildTavernScriptsJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class CardQuickReplyImportTest {

    @Test
    fun extractsQuickRepliesFromV2CardExtensionsQrSetObject() {
        val cardJson = Json.parseToJsonElement(
            """
            {
              "spec": "chara_card_v2",
              "spec_version": "2.0",
              "data": {
                "name": "测试角色",
                "description": "desc",
                "first_mes": "你好！",
                "extensions": {
                  "quick_replies": {
                    "name": "战斗指令",
                    "qrList": [
                      { "label": "攻击", "message": "/echo attack", "executeOnStartup": false },
                      { "label": "防御", "message": "/echo defend", "executeOnUser": true }
                    ]
                  }
                }
              }
            }
            """.trimIndent()
        ).jsonObject

        val (assistant, _) = parseCardJson(cardJson)
        val qrs = extractCardQuickReplies(assistant)
        assertEquals(2, qrs.size)
        assertEquals("攻击", qrs[0].title)
        assertEquals("/echo attack", qrs[0].content)
        assertEquals("战斗指令", qrs[0].setName)
        assertEquals("防御", qrs[1].title)
        assertTrue(qrs[1].executeOnUser)
        assertTrue(qrs[1].autoExecute)
    }

    @Test
    fun extractsQuickRepliesFromQuickReplyV2SetsAndStringifiedQr() {
        val cardJson = Json.parseToJsonElement(
            """
            {
              "spec": "chara_card_v3",
              "spec_version": "3.0",
              "data": {
                "name": "V3角色",
                "description": "desc",
                "first_mes": "开场白",
                "extensions": {
                  "quickReplyV2": {
                    "sets": {
                      "默认集": {
                        "qrList": [
                          { "label": "查看状态", "message": "/status" }
                        ]
                      }
                    }
                  },
                  "qr": "[{\"label\":\"继续\",\"message\":\"请继续\"}]"
                }
              }
            }
            """.trimIndent()
        ).jsonObject

        val (assistant, _) = parseCardJson(cardJson)
        val qrs = extractCardQuickReplies(assistant)
        assertEquals(2, qrs.size)
        assertEquals(listOf("查看状态", "继续"), qrs.map { it.title })
        assertEquals("默认集", qrs[0].setName)
    }

    @Test
    fun presetLegacyButtonsAndGlobalScriptCoexistInBuildTavernScriptsJson() {
        val injectionId = Uuid.random()
        val presetGroup = "4A预设"
        val assistant = Assistant(
            name = "测试助手",
            modeInjectionIds = setOf(injectionId),
        )
        val settings = Settings(
            tavernGlobalScriptsEnabled = true,
            tavernGlobalScripts = """
                [
                  {
                    "type": "script",
                    "id": "twintail-1",
                    "name": "双马尾插件",
                    "enabled": true,
                    "content": "console.log('ok')",
                    "button": { "enabled": true, "buttons": [{ "name": "⚙ 双马尾插件", "visible": true }] }
                  }
                ]
            """.trimIndent(),
            modeInjections = listOf(
                PromptInjection.ModeInjection(
                    id = injectionId,
                    name = "主提示词",
                    presetGroup = presetGroup,
                    enabled = true,
                )
            ),
            tavernPresets = """
                {
                  "4A预设": {
                    "extensions": {
                      "TavernHelper_scripts": [
                        {
                          "id": "4a-1",
                          "name": "4A专用版",
                          "enabled": true,
                          "content": "console.log('4a')",
                          "buttons": [
                            { "name": "🛡️ 防路由状态", "visible": true },
                            { "name": "⚙️ 切换防路由模式", "visible": true }
                          ]
                        }
                      ]
                    }
                  }
                }
            """.trimIndent(),
        )

        val mergedRaw = buildTavernScriptsJson(assistant, settings)
        val root = Json.parseToJsonElement(mergedRaw).jsonObject
        val scripts = root["tavern_helper"]!!.jsonObject["scripts"] as JsonArray
        assertEquals(2, scripts.size)
        val allButtonNames = scripts.flatMap { sc ->
            val btnObj = sc.jsonObject["button"] as? JsonObject
            val arr = btnObj?.get("buttons") as? JsonArray ?: JsonArray(emptyList())
            arr.mapNotNull { it.jsonObject["name"]?.toString()?.trim('"') }
        }
        assertEquals(listOf("⚙ 双马尾插件", "🛡️ 防路由状态", "⚙️ 切换防路由模式"), allButtonNames)
    }
}

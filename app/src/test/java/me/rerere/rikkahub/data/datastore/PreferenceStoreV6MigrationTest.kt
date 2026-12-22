package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.datastore.migration.backfillGeminiHeliumModels
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferenceStoreV6MigrationTest {

    @Test
    fun backfillGeminiHeliumModels_repairsEmptyAndMissingAbilitiesOnly() {
        val input = """
            [
              {
                "type": "openai",
                "name": "Relay",
                "models": [
                  {
                    "modelId": "pg-gemini-helium",
                    "displayName": "pg-gemini-helium",
                    "inputModalities": ["TEXT"],
                    "abilities": []
                  },
                  {
                    "modelId": "GEMINI-HELIUM",
                    "displayName": "GEMINI-HELIUM"
                  },
                  {
                    "modelId": "google/gemini-helium",
                    "displayName": "google/gemini-helium",
                    "inputModalities": ["TEXT", "IMAGE"],
                    "abilities": null
                  },
                  {
                    "modelId": "gemini-helium",
                    "displayName": "gemini-helium",
                    "inputModalities": ["TEXT"],
                    "abilities": ["TOOL"]
                  },
                  {
                    "modelId": "custom-text-only",
                    "displayName": "custom-text-only",
                    "inputModalities": ["TEXT"],
                    "abilities": []
                  },
                  {
                    "modelId": "gemini-helium-image",
                    "displayName": "gemini-helium-image",
                    "inputModalities": ["TEXT"],
                    "abilities": []
                  }
                ]
              }
            ]
        """.trimIndent()

        val once = backfillGeminiHeliumModels(input)
        // 幂等性：重复执行结果完全一致
        assertEquals(once, backfillGeminiHeliumModels(once))

        val result = JsonInstant.parseToJsonElement(once).jsonArray
        val models = result[0].jsonObject["models"]!!.jsonArray

        // 空/缺失/null 能力的 helium 被补齐 TOOL + REASONING 与 IMAGE 输入
        for (idx in listOf(0, 1, 2)) {
            assertEquals(
                listOf("TOOL", "REASONING"),
                models[idx].jsonObject["abilities"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals(
                listOf("TEXT", "IMAGE"),
                models[idx].jsonObject["inputModalities"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
        }

        // 已保留部分能力（用户可能手动关闭了 REASONING）的 helium 保持原样
        assertEquals(
            listOf("TOOL"),
            models[3].jsonObject["abilities"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("TEXT"),
            models[3].jsonObject["inputModalities"]!!.jsonArray.map { it.jsonPrimitive.content },
        )

        // 非 helium 模型及 image 变体保持原样
        assertEquals(JsonArray(emptyList()), models[4].jsonObject["abilities"]!!.jsonArray)
        assertEquals(JsonArray(emptyList()), models[5].jsonObject["abilities"]!!.jsonArray)
    }

    @Test
    fun settingsJsonMigrator_runsV6BackfillOnRestoredBackupAndHandlesMalformedJson() {
        val backup = """
            {"providers":[{"type":"openai","models":[{"modelId":"pg-gemini-helium","inputModalities":["TEXT"],"abilities":[]}]}]}
        """.trimIndent()
        val migrated = SettingsJsonMigrator.migrate(backup)
        val model = JsonInstant.parseToJsonElement(migrated)
            .jsonObject["providers"]!!.jsonArray[0]
            .jsonObject["models"]!!.jsonArray[0].jsonObject
        assertEquals(
            listOf("TOOL", "REASONING"),
            model["abilities"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertTrue(model["inputModalities"]!!.jsonArray.map { it.jsonPrimitive.content }.contains("IMAGE"))

        assertEquals("not json", backfillGeminiHeliumModels("not json"))
    }
}

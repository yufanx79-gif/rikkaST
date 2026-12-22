package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.registry.ModelRegistry
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull

/**
 * 补齐旧版本里已保存但尚未被 ModelRegistry 识别的 Gemini Helium（`gemini-helium` 不含 `4`）模型能力。
 *
 * 仅在模型 `abilities` 缺失或为空数组时回填 `TOOL` + `REASONING`（若同时缺视觉输入则一并补 `TEXT` + `IMAGE`），
 * 避免覆盖用户已显式保留部分能力、仅手动关掉思考的情况。
 */
class PreferenceStoreV6Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val version = currentData[SettingsStore.VERSION]
        return version == null || version < 6
    }

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()
        prefs[SettingsStore.PROVIDERS]?.let { json ->
            val trimmed = json.trim()
            if (trimmed.isNotEmpty() && trimmed != "[]") {
                prefs[SettingsStore.PROVIDERS] = backfillGeminiHeliumModels(json)
            }
        }
        prefs[SettingsStore.VERSION] = 6
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

internal fun backfillGeminiHeliumModels(providersJson: String): String {
    return runCatching {
        val root = JsonInstant.parseToJsonElement(providersJson) as? JsonArray
            ?: return@runCatching providersJson
        JsonInstant.encodeToString(JsonArray(root.map(::backfillProviderHeliumModels)))
    }.getOrDefault(providersJson)
}

private fun backfillProviderHeliumModels(provider: JsonElement): JsonElement {
    val obj = provider as? JsonObject ?: return provider
    val models = obj["models"] as? JsonArray ?: return provider
    val updatedModels = models.map(::backfillHeliumModelIfUnconfigured)
    return if (updatedModels == models.toList()) {
        provider
    } else {
        JsonObject(obj + ("models" to JsonArray(updatedModels)))
    }
}

private fun backfillHeliumModelIfUnconfigured(model: JsonElement): JsonElement {
    val obj = model as? JsonObject ?: return model
    val modelId = obj["modelId"]?.jsonPrimitiveOrNull?.contentOrNull ?: return model
    if (!ModelRegistry.GEMINI_HELIUM.match(modelId)) return model
    val abilities = obj["abilities"] as? JsonArray
    if (abilities != null && abilities.isNotEmpty()) return model

    val updated = obj.toMutableMap()
    updated["abilities"] = JsonArray(
        listOf(
            JsonPrimitive(ModelAbility.TOOL.name),
            JsonPrimitive(ModelAbility.REASONING.name),
        )
    )
    val inputModalities = obj["inputModalities"] as? JsonArray
    val hasImageInput = inputModalities?.any {
        it.jsonPrimitiveOrNull?.contentOrNull == Modality.IMAGE.name
    } == true
    if (!hasImageInput) {
        updated["inputModalities"] = JsonArray(
            listOf(
                JsonPrimitive(Modality.TEXT.name),
                JsonPrimitive(Modality.IMAGE.name),
            )
        )
    }
    return JsonObject(updated)
}

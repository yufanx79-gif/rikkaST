package me.rerere.rikkahub.data.st.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import kotlin.uuid.Uuid

/**
 * [v228 S5] ST 世界书事件载荷构造（纯函数 -> 可单测）。
 *
 * 真源（`public/scripts/world-info.js`）：
 * - `WORLDINFO_ENTRIES_LOADED`（`events.js:97`）在 `:4604` 发，载荷 `{globalLore, characterLore, chatLore, personaLore}`
 *   —— 全部世界书**加载完成、扫描开始之前**；四个数组里的元素是官方 WorldInfoEntry 对象。
 * - `WORLDINFO_SCAN_DONE`（`events.js:98`）在 `:5149-5175` 发（注释原文「after each scan loop」），载荷 `args`
 *   形状见 `:5150-5174`：state{current,next,loopCount} / new{all,successful} / activated{entries,text} /
 *   sortedEntries / recursionDelay{availableLevels,currentLevel} / budget{current,overflowed} / timedEffects。
 * - `WORLD_INFO_ACTIVATED`（`events.js:73`）在 `:900-903` 发（扫描完成且 `!isDryRun && allActivatedEntries.size > 0`），
 *   载荷为最终激活条目 JSON 数组，包含 `uid`/`comment`/`content`/`position`(0..7)/`depth`/`role`(0/1/2)/`order`/`outletName`/`world`，
 *   供 `JS-Slash-Runner` WI Tracer (`trace.ts:124-138`) 与 `LittleWhiteBox` 消费。
 *
 * ⚠️ 用 kotlinx.serialization（而不是 org.json）：本文件要能被 **JVM 单测**直接跑真值断言
 *   （org.json 在 unit test 里是 android.jar 桩，`JSONObject.put` 会抛 "not mocked"）。
 */
internal object TavernWorldInfoEvents {

    const val EVENT_ENTRIES_LOADED = "worldinfo_entries_loaded" // ST events.js:97
    const val EVENT_SCAN_DONE = "worldinfo_scan_done"           // ST events.js:98
    const val EVENT_WORLD_INFO_ACTIVATED = "world_info_activated" // ST events.js:73

    private val json = Json

    /** 本地扫描状态 -> 官方 `scan_state` 数值（world-info.js:43-51）。 */
    fun mapState(local: Int): Int = when (local) {
        0 -> 1   // INITIAL
        1 -> 2   // RECURSION
        2 -> 3   // MIN_ACTIVATIONS
        else -> 0 // NONE（本地 -1 = 无下一步）
    }

    /** 本地 [InjectionPosition] -> 官方 `world_info_position` 数值（world-info.js:855-864）。 */
    fun mapPosition(position: InjectionPosition): Int = when (position) {
        InjectionPosition.BEFORE_CHARACTER -> 0
        InjectionPosition.AFTER_CHARACTER -> 1
        InjectionPosition.BEFORE_AUTHOR_NOTE, InjectionPosition.AUTHOR_NOTE -> 2
        InjectionPosition.AFTER_AUTHOR_NOTE -> 3
        InjectionPosition.AT_DEPTH -> 4
        InjectionPosition.EM_TOP -> 5
        InjectionPosition.EM_BOTTOM -> 6
        InjectionPosition.OUTLET -> 7
        else -> 0
    }

    /** 本地 [MessageRole] -> 官方 `extension_prompt_roles` 数值（0=system, 1=user, 2=assistant）。 */
    fun mapRole(role: MessageRole): Int = when (role) {
        MessageRole.USER -> 1
        MessageRole.ASSISTANT -> 2
        else -> 0
    }

    /** 单条目 -> 官方 WorldInfoEntry 的**同名字段子集**（保留既有契约，不破坏旧测试）。 */
    fun entryJson(entry: PromptInjection.RegexInjection, uid: Int): JsonObject = buildJsonObject {
        put("uid", uid)
        putJsonArray("key") { entry.keywords.forEach { add(it) } }
        putJsonArray("keysecondary") { entry.secondaryKeys.forEach { add(it) } }
        put("content", entry.content)
        put("comment", entry.name)
        put("disable", !entry.enabled)          // ST disable = !本地 enabled
        put("constant", entry.constantActive)
        // [v249] 此前漏发：ST 事件订阅方（插件）读到的条目没有 vectorized，
        // 与 entryToStJson 的下发路径不一致，导致同一份世界书在两条路径上策略类型不同。
        put("vectorized", entry.vectorized)
        put("selective", entry.selective)
        put("order", entry.priority)            // ST order = 本地 priority
        put("probability", entry.probability)
        put("useProbability", entry.useProbability)
        put("group", entry.group)
        put("group_weight", entry.groupWeight)
        put("sticky", entry.sticky)
        put("cooldown", entry.cooldown)
        put("delay", entry.delay)
        put("excludeRecursion", entry.excludeRecursion)
        put("preventRecursion", entry.preventRecursion)
        put("delayUntilRecursion", entry.delayUntilRecursion)
        put("scanDepth", entry.scanDepth)       // Int? -> null 时写 JsonNull
        put("caseSensitive", entry.caseSensitive)
        put("matchWholeWords", entry.matchWholeWords)
        put("automationId", entry.automationId)
    }

    /**
     * `WORLD_INFO_ACTIVATED` 专用条目 JSON：在 [entryJson] 基础上补齐放置与来源字段
     * （`position` 0..7、`depth`、`role` 0..2、`outletName`、`world`），
     * 完全对齐 `JS-Slash-Runner` WI Tracer (`trace.ts:128-137`) 与 `LittleWhiteBox`。
     */
    fun activatedEntryJson(
        entry: PromptInjection.RegexInjection,
        uid: Int,
        worldName: String = "",
    ): JsonObject = buildJsonObject {
        entryJson(entry, uid).forEach { (k, v) -> put(k, v) }
        put("position", mapPosition(entry.position))
        put("depth", entry.injectDepth)
        put("role", mapRole(entry.role))
        put("outletName", entry.outletName)
        put("world", worldName)
    }

    /** `WORLD_INFO_ACTIVATED`（world-info.js:900-903）：最终激活条目 JSON 数组。 */
    fun activatedPayload(
        entries: List<PromptInjection.RegexInjection>,
        worldByEntryId: Map<Uuid, String> = emptyMap(),
    ): String = buildJsonArray {
        entries.forEachIndexed { index, entry ->
            add(activatedEntryJson(entry, uid = index, worldName = worldByEntryId[entry.id].orEmpty()))
        }
    }.toString()

    fun entryArray(entries: List<PromptInjection.RegexInjection>): JsonArray =
        buildJsonArray { entries.forEachIndexed { index, entry -> add(entryJson(entry, index)) } }

    /** `WORLDINFO_ENTRIES_LOADED`（world-info.js:4604）。 */
    fun entriesLoadedPayload(
        globalLore: List<PromptInjection.RegexInjection>,
        characterLore: List<PromptInjection.RegexInjection>,
        chatLore: List<PromptInjection.RegexInjection> = emptyList(),
        personaLore: List<PromptInjection.RegexInjection> = emptyList(),
    ): String = buildJsonObject {
        put("globalLore", entryArray(globalLore))
        put("characterLore", entryArray(characterLore))
        put("chatLore", entryArray(chatLore))
        put("personaLore", entryArray(personaLore))
    }.toString()

    /** `WORLDINFO_SCAN_DONE`（world-info.js:5150-5175）。 */
    fun scanDonePayload(
        loopCount: Int,
        currentState: Int,
        nextState: Int,
        newAll: List<PromptInjection.RegexInjection>,
        newSuccessful: List<PromptInjection.RegexInjection>,
        activatedEntries: List<PromptInjection.RegexInjection>,
        activatedText: String,
        sortedEntriesJson: JsonArray,
        recursionLevel: Int,
        availableLevels: List<Int>,
        budget: Int,
        overflowed: Boolean,
        stickyEffects: Map<Uuid, Int> = emptyMap(),
        cooldownEffects: Map<Uuid, Int> = emptyMap(),
        delayEffects: Map<Uuid, Int> = emptyMap(),
    ): String = buildJsonObject {
        putJsonObject("state") {
            put("current", mapState(currentState))
            put("next", mapState(nextState))
            put("loopCount", loopCount)
        }
        putJsonObject("new") {
            put("all", entryArray(newAll))
            put("successful", entryArray(newSuccessful))
        }
        putJsonObject("activated") {
            put("entries", entryArray(activatedEntries))
            put("text", activatedText)
        }
        put("sortedEntries", sortedEntriesJson)
        putJsonObject("recursionDelay") {
            putJsonArray("availableLevels") { availableLevels.forEach { add(it) } }
            put("currentLevel", recursionLevel)
        }
        putJsonObject("budget") {
            put("current", budget)
            put("overflowed", overflowed)
        }
        putJsonObject("timedEffects") {
            if (stickyEffects.any { it.value > 0 }) {
                putJsonObject("sticky") {
                    stickyEffects.filterValues { it > 0 }.forEach { (id, v) -> put(id.toString(), v) }
                }
            }
            if (cooldownEffects.any { it.value > 0 }) {
                putJsonObject("cooldown") {
                    cooldownEffects.filterValues { it > 0 }.forEach { (id, v) -> put(id.toString(), v) }
                }
            }
            if (delayEffects.any { it.value > 0 }) {
                putJsonObject("delay") {
                    delayEffects.filterValues { it > 0 }.forEach { (id, v) -> put(id.toString(), v) }
                }
            }
        }
    }.toString()

    /** 排序条目数组（uid = 数组下标）；只在真的有人订阅时才构造（见 collectInjections）。 */
    fun sortedEntriesJson(entries: List<Pair<Lorebook, PromptInjection.RegexInjection>>): JsonArray =
        buildJsonArray { entries.forEachIndexed { index, (_, entry) -> add(entryJson(entry, index)) } }

    /** 供测试/诊断：把 JSON 字符串解析回对象。 */
    fun parse(payload: String): JsonObject = json.parseToJsonElement(payload).let { it as JsonObject }
}

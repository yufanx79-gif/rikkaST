package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.keyMatches
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.st.runtime.TavernWorldInfoEvents
import me.rerere.rikkahub.data.st.runtime.TimedEffectRecord
import me.rerere.rikkahub.data.st.runtime.WorldInfoTimedEffectsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.uuid.Uuid

/**
 * Dim 4 世界书引擎与 SillyTavern (public/scripts/world-info.js) 逐行对齐测试。
 * 覆盖：timedEffects 区间模型（删楼/回滚/重生成/sticky→cooldown/isDryRun/旧格式兼容/cloneScope/clearScope）、
 * minActivations/depthMax、delay_until_recursion 首轮开放、WORLD_INFO_ACTIVATED 广播、
 * 关键词宏替换与 matchWholeWords、跨轮预算、Inclusion Groups 多分组、OUTLET 降序与 scopeKey 隔离。
 */
class WorldInfoParityAuditTest {

    private fun wiEntry(
        name: String,
        keywords: List<String> = emptyList(),
        content: String = "CONTENT_$name",
        priority: Int = 100,
        position: InjectionPosition = InjectionPosition.BEFORE_CHARACTER,
        injectDepth: Int = 4,
        role: MessageRole = MessageRole.SYSTEM,
        sticky: Int = 0,
        cooldown: Int = 0,
        delay: Int = 0,
        delayUntilRecursion: Int = 0,
        preventRecursion: Boolean = false,
        excludeRecursion: Boolean = false,
        group: String = "",
        outletName: String = "",
        matchWholeWords: Boolean = false,
        caseSensitive: Boolean = false,
        constantActive: Boolean = false,
        ignoreBudget: Boolean = false,
        automationId: String = "",
    ) = PromptInjection.RegexInjection(
        id = Uuid.random(),
        name = name,
        enabled = true,
        priority = priority,
        position = position,
        content = content,
        injectDepth = injectDepth,
        role = role,
        keywords = keywords,
        sticky = sticky,
        cooldown = cooldown,
        delay = delay,
        delayUntilRecursion = delayUntilRecursion,
        preventRecursion = preventRecursion,
        excludeRecursion = excludeRecursion,
        group = group,
        outletName = outletName,
        matchWholeWords = matchWholeWords,
        caseSensitive = caseSensitive,
        constantActive = constantActive,
        ignoreBudget = ignoreBudget,
        automationId = automationId,
    )

    @Test
    fun `sticky=1 stays active for 1 subsequent turn in legacy map mode`() {
        val e = wiEntry(name = "StickyOne", keywords = listOf("dragon"), sticky = 1)
        val book = Lorebook(name = "MainBook", entries = listOf(e))
        val assistant = Assistant(lorebookIds = setOf(book.id))
        val stickyMap = mutableMapOf<Uuid, Int>()
        val cooldownMap = mutableMapOf<Uuid, Int>()

        val turn1 = transformMessages(
            messages = listOf(UIMessage.user("I saw a dragon")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = stickyMap,
            cooldownEntries = cooldownMap,
        )
        assertTrue("Turn 1 must inject StickyOne", turn1.any { it.toText().contains("CONTENT_StickyOne") })

        val turn2 = transformMessages(
            messages = listOf(
                UIMessage.user("I saw a dragon"),
                UIMessage.assistant("Tell me more"),
                UIMessage.user("Nothing related here"),
            ),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = stickyMap,
            cooldownEntries = cooldownMap,
            worldInfoDepth = 1,
        )
        assertTrue("Turn 2 must keep StickyOne active", turn2.any { it.toText().contains("CONTENT_StickyOne") })
    }

    @Test
    fun `record-based timedEffects handle sticky to protected cooldown, delete rollback, and regenerate`() {
        val e = wiEntry(name = "TimedEntry", keywords = listOf("phoenix"), sticky = 2, cooldown = 1)
        val book = Lorebook(name = "MainBook", entries = listOf(e))
        val assistant = Assistant(lorebookIds = setOf(book.id))
        val stickyRecs = mutableMapOf<Uuid, TimedEffectRecord>()
        val cooldownRecs = mutableMapOf<Uuid, TimedEffectRecord>()
        val stickyMap = mutableMapOf<Uuid, Int>()
        val cooldownMap = mutableMapOf<Uuid, Int>()

        // chatLen = 2: 激活，记录 start=2, end=4 (sticky=2)
        val t1 = transformMessages(
            messages = listOf(UIMessage.user("intro"), UIMessage.user("phoenix")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = stickyMap,
            cooldownEntries = cooldownMap,
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            worldInfoDepth = 1,
        )
        assertTrue(t1.any { it.toText().contains("CONTENT_TimedEntry") })
        assertEquals(TimedEffectRecord(start = 2, end = 4, protected = false), stickyRecs[e.id])

        // chatLen = 3 (无关键词): 仍在 [2, 4) 内 → sticky 保持激活
        val msg3 = listOf(UIMessage.user("intro"), UIMessage.user("phoenix"), UIMessage.user("unrelated"))
        val t2 = transformMessages(
            messages = msg3,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = stickyMap,
            cooldownEntries = cooldownMap,
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            worldInfoDepth = 1,
        )
        assertTrue("chatLen=3 must stay sticky", t2.any { it.toText().contains("CONTENT_TimedEntry") })

        // 同楼层重生成（仍 chatLen=3，无关键词）：sticky 记录仍为 [2, 4)，不会被提前扣减！
        val t2Regen = transformMessages(
            messages = msg3,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = stickyMap,
            cooldownEntries = cooldownMap,
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            worldInfoDepth = 1,
        )
        assertTrue("Regenerate at chatLen=3 must not lose sticky", t2Regen.any { it.toText().contains("CONTENT_TimedEntry") })
        assertEquals(TimedEffectRecord(start = 2, end = 4, protected = false), stickyRecs[e.id])

        // chatLen = 4（带关键词 phoenix）：4 >= end(4) → sticky 到期，立刻转入 protected cooldown [4, 5)，本轮被冷却抑制！
        val msg4 = msg3 + UIMessage.user("phoenix again")
        val t3 = transformMessages(
            messages = msg4,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = stickyMap,
            cooldownEntries = cooldownMap,
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            worldInfoDepth = 1,
        )
        assertFalse("chatLen=4 sticky ended -> protected cooldown must suppress entry", t3.any { it.toText().contains("CONTENT_TimedEntry") })
        assertEquals(TimedEffectRecord(start = 4, end = 5, protected = true), cooldownRecs[e.id])

        // chatLen = 5（带关键词 phoenix）：5 >= end(5) → cooldown 到期，重新激活！
        val msg5 = msg4 + UIMessage.user("phoenix reborn")
        val t4 = transformMessages(
            messages = msg5,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = stickyMap,
            cooldownEntries = cooldownMap,
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            worldInfoDepth = 1,
        )
        assertTrue("chatLen=5 cooldown ended -> entry must reactivate", t4.any { it.toText().contains("CONTENT_TimedEntry") })
        assertEquals(TimedEffectRecord(start = 5, end = 7, protected = false), stickyRecs[e.id])

        // 删楼回滚至 chatLen = 4（<= start=5，且无关键词）：自动清除 sticky，不会幽灵生效！
        val msgRollback = listOf(
            UIMessage.user("a"),
            UIMessage.assistant("b"),
            UIMessage.user("c"),
            UIMessage.user("clean message"),
        )
        val tRollback = transformMessages(
            messages = msgRollback,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = stickyMap,
            cooldownEntries = cooldownMap,
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            worldInfoDepth = 1,
        )
        assertFalse("Delete/rollback to chatLen<=start must clear sticky", tRollback.any { it.toText().contains("CONTENT_TimedEntry") })
        assertFalse("stickyRecords must be cleared after rollback", stickyRecs.containsKey(e.id))
    }

    @Test
    fun `isDryRun does not mutate timedEffects or broadcast WORLD_INFO_ACTIVATED`() {
        val e = wiEntry(name = "DryEntry", keywords = listOf("crystal"), sticky = 2)
        val book = Lorebook(name = "Book", entries = listOf(e))
        val assistant = Assistant(lorebookIds = setOf(book.id))
        val stickyRecs = mutableMapOf<Uuid, TimedEffectRecord>()
        val cooldownRecs = mutableMapOf<Uuid, TimedEffectRecord>()
        val events = mutableListOf<Pair<String, String>>()

        val res = transformMessages(
            messages = listOf(UIMessage.user("crystal")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            isDryRun = true,
            worldInfoEventSink = { name, payload -> events += name to payload },
        )
        assertTrue(res.any { it.toText().contains("CONTENT_DryEntry") })
        assertTrue("Dry run must not write stickyRecords", stickyRecs.isEmpty())
        assertFalse("Dry run must not emit world_info_activated", events.any { it.first == TavernWorldInfoEvents.EVENT_WORLD_INFO_ACTIVATED })
    }

    @Test
    fun `minActivations respects minActivationsDepthMax strictly and is not truncated by maxRecursionSteps`() {
        val eDeep3 = wiEntry(name = "Depth3", keywords = listOf("alpha"))
        val eDeep4 = wiEntry(name = "Depth4", keywords = listOf("omega"))
        val book = Lorebook(name = "Book", entries = listOf(eDeep3, eDeep4))
        val assistant = Assistant(lorebookIds = setOf(book.id))

        val messages = listOf(
            UIMessage.user("omega"),
            UIMessage.assistant("alpha"),
            UIMessage.user("filler 1"),
            UIMessage.assistant("filler 2"),
        )

        val capped = transformMessages(
            messages = messages,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            worldInfoDepth = 1,
            worldInfoMinActivations = 2,
            worldInfoMinActivationsDepthMax = 3,
            worldInfoMaxRecursionSteps = 1, // 残留 maxRecursionSteps=1 不得截断 minActivations 深度递增
        )
        val cappedText = capped.joinToString("\n") { it.toText() }
        assertTrue("Should activate Depth3 within depthMax=3", cappedText.contains("CONTENT_Depth3"))
        assertFalse("Must NOT overshoot minActivationsDepthMax=3 to activate Depth4", cappedText.contains("CONTENT_Depth4"))

        val full = transformMessages(
            messages = messages,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            worldInfoDepth = 1,
            worldInfoMinActivations = 2,
            worldInfoMinActivationsDepthMax = 4,
        )
        val fullText = full.joinToString("\n") { it.toText() }
        assertTrue(fullText.contains("CONTENT_Depth3"))
        assertTrue(fullText.contains("CONTENT_Depth4"))
    }

    @Test
    fun `delayUntilRecursion=1 activates on first recursion pass without wasting an extra loop`() {
        val seed = wiEntry(name = "Seed", keywords = listOf("start"), content = "mentions secret_gate")
        val delayed = wiEntry(name = "Delayed1", keywords = listOf("secret_gate"), delayUntilRecursion = 1)
        val book = Lorebook(name = "Book", entries = listOf(seed, delayed))
        val assistant = Assistant(lorebookIds = setOf(book.id))

        val result = transformMessages(
            messages = listOf(UIMessage.user("start")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            worldInfoRecursive = true,
            worldInfoMaxRecursionSteps = 2,
        )
        val text = result.joinToString("\n") { it.toText() }
        assertTrue("Seed must activate", text.contains("mentions secret_gate"))
        assertTrue("Delayed1 (level=1) must activate on first recursion loop", text.contains("CONTENT_Delayed1"))
    }

    @Test
    fun `cross-loop budget accounts for preventRecursion entries`() {
        // budget = 10% of 100 = 10 tokens (heuristic/bpe)
        val bigPrevent = wiEntry(
            name = "BigPrevent",
            keywords = listOf("go"),
            content = "alpha beta gamma delta epsilon zeta eta theta",
            preventRecursion = true,
            priority = 200,
        )
        val triggerRecurse = wiEntry(
            name = "SeedRec",
            keywords = listOf("go"),
            content = "wake_next",
            priority = 150,
        )
        val secondLoop = wiEntry(
            name = "SecondLoop",
            keywords = listOf("wake_next"),
            content = "omega psi chi phi upsilon tau sigma rho pi omicron",
            priority = 100,
        )
        val book = Lorebook(name = "Book", entries = listOf(bigPrevent, triggerRecurse, secondLoop))
        val assistant = Assistant(lorebookIds = setOf(book.id))

        val res = transformMessages(
            messages = listOf(UIMessage.user("go")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            worldInfoRecursive = true,
            worldInfoBudget = 100,
            worldInfoBudgetCap = 14,
            maxContextTokens = 1000,
        )
        val text = res.joinToString("\n") { it.toText() }
        assertTrue(text.contains("alpha beta"))
        assertFalse("SecondLoop must overflow because BigPrevent already consumed budget", text.contains("omega psi"))
    }

    @Test
    fun `WORLD_INFO_ACTIVATED event is broadcast with JS-Slash-Runner WI Tracer fields`() {
        val eDepth = wiEntry(
            name = "DepthNote",
            keywords = listOf("castle"),
            content = "Castle lore",
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 2,
            role = MessageRole.ASSISTANT,
            priority = 77,
        )
        val book = Lorebook(name = "RealmBook", entries = listOf(eDepth))
        val assistant = Assistant(lorebookIds = setOf(book.id))
        val events = mutableListOf<Pair<String, String>>()

        transformMessages(
            messages = listOf(UIMessage.user("We approach the castle")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            worldInfoEventSink = { name, payload -> events += name to payload },
        )

        val activatedEvent = events.firstOrNull { it.first == TavernWorldInfoEvents.EVENT_WORLD_INFO_ACTIVATED }
        assertTrue("Expected world_info_activated event to be emitted", activatedEvent != null)
        val arr = kotlinx.serialization.json.Json.parseToJsonElement(activatedEvent!!.second).jsonArray
        assertEquals(1, arr.size)
        val item = arr[0].jsonObject
        assertEquals(0, item["uid"]!!.jsonPrimitive.int)
        assertEquals("DepthNote", item["comment"]!!.jsonPrimitive.content)
        assertEquals("Castle lore", item["content"]!!.jsonPrimitive.content)
        assertEquals(4, item["position"]!!.jsonPrimitive.int)
        assertEquals(2, item["depth"]!!.jsonPrimitive.int)
        assertEquals(2, item["role"]!!.jsonPrimitive.int)
        assertEquals(77, item["order"]!!.jsonPrimitive.int)
        assertEquals("RealmBook", item["world"]!!.jsonPrimitive.content)
        assertEquals("", item["outletName"]!!.jsonPrimitive.content)
    }

    @Test
    fun `keywords substitute char and user macros before matching`() {
        val e = wiEntry(name = "CharKey", keywords = listOf("{{char}}", "{{user}}"))
        val book = Lorebook(name = "Book", entries = listOf(e))
        val assistant = Assistant(name = "Seraphina", lorebookIds = setOf(book.id))

        val result = transformMessages(
            messages = listOf(UIMessage.user("Hello Seraphina!")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            userName = "Alice",
        )
        assertTrue(result.any { it.toText().contains("CONTENT_CharKey") })
    }

    @Test
    fun `matchWholeWords aligns with ST for punctuation, multi-word phrases, and CJK`() {
        assertTrue(keyMatches("cat", "the cat sat", useRegex = false, caseSensitive = false, matchWholeWords = true))
        assertFalse(keyMatches("cat", "catalog", useRegex = false, caseSensitive = false, matchWholeWords = true))
        assertTrue(keyMatches("C++", "we use C++ here", useRegex = false, caseSensitive = false, matchWholeWords = true))
        assertTrue(keyMatches("#status", "check #status now", useRegex = false, caseSensitive = false, matchWholeWords = true))
        assertTrue(keyMatches("dark tower", "enter the dark tower!", useRegex = false, caseSensitive = false, matchWholeWords = true))
        assertTrue(keyMatches("长安", "我去了长安城", useRegex = false, caseSensitive = false, matchWholeWords = true))
        assertFalse(keyMatches("C++", "we use C-- here", useRegex = false, caseSensitive = false, matchWholeWords = false))
    }

    @Test
    fun `multi-group inclusion entry is never duplicated and outlet joins descending by order`() {
        val multi = wiEntry(name = "Multi", keywords = listOf("fire"), group = "G1, G2")
        val outLow = wiEntry(name = "OutLow", keywords = listOf("fire"), position = InjectionPosition.OUTLET, outletName = "lore", content = "LOW", priority = 10)
        val outHigh = wiEntry(name = "OutHigh", keywords = listOf("fire"), position = InjectionPosition.OUTLET, outletName = "lore", content = "HIGH", priority = 90)
        val book = Lorebook(name = "Book", entries = listOf(multi, outLow, outHigh))
        val assistant = Assistant(lorebookIds = setOf(book.id))
        var capturedOutlets: Map<String, String> = emptyMap()

        val result = transformMessages(
            messages = listOf(UIMessage.user("fire")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            outletSink = { capturedOutlets = it },
        )
        val combined = result.joinToString("\n") { it.toText() }
        assertEquals(1, Regex("CONTENT_Multi").findAll(combined).count())
        assertEquals("HIGH\nLOW", capturedOutlets["lore"])
    }

    @Test
    fun `WorldInfoTimedEffectsStore round-trips records, migrates legacy JSON, clones with maxChatLength, and clearScope cleans memory and disk`() {
        val tmpDir = createTempDirectory("wi-timed-test").toFile()
        try {
            val store = WorldInfoTimedEffectsStore(tmpDir)
            val idKeep = Uuid.random()
            val idFuture = Uuid.random()
            val idProtected = Uuid.random()

            // 1. 写入新版记录并验证 round-trip
            store.saveFull(
                scopeKey = "a1:c1",
                sticky = mapOf(idKeep to 2, idFuture to 3),
                cooldown = mapOf(idProtected to 1),
                delay = emptyMap(),
                stickyRecords = mapOf(
                    idKeep to TimedEffectRecord(start = 2, end = 5, protected = false),
                    idFuture to TimedEffectRecord(start = 8, end = 11, protected = false),
                ),
                cooldownRecords = mapOf(
                    idProtected to TimedEffectRecord(start = 8, end = 10, protected = true),
                ),
            )
            val loaded = store.loadFull("a1:c1")
            assertEquals(TimedEffectRecord(2, 5, false), loaded.stickyRecords[idKeep])
            assertEquals(TimedEffectRecord(8, 11, false), loaded.stickyRecords[idFuture])
            assertEquals(TimedEffectRecord(8, 10, true), loaded.cooldownRecords[idProtected])

            // 2. cloneScope 带 maxChatLength=6：剔除 start>=6 且 !protected 的 idFuture，保留 idKeep 和 protected 的 idProtected
            store.cloneScope("a1:c1", "a1:c2", maxChatLength = 6)
            val cloned = store.loadFull("a1:c2")
            assertTrue(cloned.stickyRecords.containsKey(idKeep))
            assertFalse("Future sticky record must be pruned on fork", cloned.stickyRecords.containsKey(idFuture))
            assertTrue("Protected cooldown record must be preserved", cloned.cooldownRecords.containsKey(idProtected))

            // 3. 旧版纯 Map<String, Int> JSON 无损加载
            val legacyId = Uuid.random()
            val legacyFile = File(tmpDir, "st_runtime/wi_timed_effects/legacy_scope.json")
            legacyFile.parentFile?.mkdirs()
            legacyFile.writeText("""{"sticky":{"$legacyId":3},"cooldown":{},"delay":{}}""")
            val legacyLoaded = store.loadFull("legacy_scope")
            assertEquals(3, legacyLoaded.sticky[legacyId])
            assertTrue(legacyLoaded.stickyRecords.isEmpty())

            // 4. clearScope 一站式清理内存 + automationIds + 磁盘
            PromptInjectionTransformer.attachTimedEffectsStore(store)
            PromptInjectionTransformer.setTimedEffect("a1:c1", idKeep, "sticky", 4)
            PromptInjectionTransformer.recordActivatedAutomationIds("a1:c1", listOf("auto-1"))
            assertEquals(4, PromptInjectionTransformer.getTimedEffect("a1:c1", idKeep, "sticky"))
            assertEquals(listOf("auto-1"), PromptInjectionTransformer.getLastActivatedAutomationIds("a1:c1"))

            PromptInjectionTransformer.clearScope("a1:c1")
            assertEquals(0, PromptInjectionTransformer.getTimedEffect("a1:c1", idKeep, "sticky"))
            assertTrue(PromptInjectionTransformer.getLastActivatedAutomationIds("a1:c1").isEmpty())
            assertTrue(store.loadFull("a1:c1").isEmpty())
        } finally {
            PromptInjectionTransformer.attachTimedEffectsStore(null)
            PromptInjectionTransformer.resetTimedEffectsMemoryForTest()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `automationIds are isolated by scopeKey instead of hardcoded default`() {
        PromptInjectionTransformer.resetTimedEffectsMemoryForTest()
        val e = wiEntry(name = "AutoEntry", keywords = listOf("ping"), automationId = "qr-42")
        val book = Lorebook(name = "Book", entries = listOf(e))
        val assistant = Assistant(lorebookIds = setOf(book.id))

        transformMessages(
            messages = listOf(UIMessage.user("ping")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            scopeKey = "${assistant.id}:conv-99",
        )
        assertEquals(listOf("qr-42"), PromptInjectionTransformer.getLastActivatedAutomationIds("${assistant.id}:conv-99"))
        assertTrue(PromptInjectionTransformer.getLastActivatedAutomationIds("${assistant.id}:default").isEmpty())
    }

    @Test
    fun `isDryRun does not overwrite activatedAutomationIds and matches live timedEffects on legacy and sticky-to-cooldown`() {
        PromptInjectionTransformer.resetTimedEffectsMemoryForTest()
        val scope = "a-dry:conv-1"
        PromptInjectionTransformer.recordActivatedAutomationIds(scope, listOf("existing-auto"))

        // 场景 1：sticky 刚好到期且有 cooldown=1 → dry-run 也必须抑制激活，且不修改 stickyRecords/cooldownRecords/automationIds
        val eTimed = wiEntry(name = "DryTimed", keywords = listOf("ember"), sticky = 2, cooldown = 1, automationId = "dry-auto")
        // 场景 2：仅存在于 legacySticky（例如 /wi-set-timed-effect 刚设置）→ dry-run 必须识别为 sticky 激活，且不写入 stickyRecords
        val eLegacy = wiEntry(name = "DryLegacy", keywords = listOf("never_matches"), sticky = 1)
        val book = Lorebook(name = "Book", entries = listOf(eTimed, eLegacy))
        val assistant = Assistant(lorebookIds = setOf(book.id))

        val stickyRecs = mutableMapOf(eTimed.id to TimedEffectRecord(start = 2, end = 4, protected = false))
        val cooldownRecs = mutableMapOf<Uuid, TimedEffectRecord>()
        val legacySticky = mutableMapOf(eLegacy.id to 2)
        val legacyCooldown = mutableMapOf<Uuid, Int>()

        val msgs = listOf(
            UIMessage.user("m1"),
            UIMessage.assistant("m2"),
            UIMessage.user("m3"),
            UIMessage.user("ember"),
        )
        val res = transformMessages(
            messages = msgs,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            activeStickyEntries = legacySticky,
            cooldownEntries = legacyCooldown,
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            isDryRun = true,
            scopeKey = scope,
            worldInfoDepth = 1,
        )
        val text = res.joinToString("\n") { it.toText() }
        assertFalse("Dry run must suppress entry whose sticky ended with cooldown > 0", text.contains("CONTENT_DryTimed"))
        assertTrue("Dry run must still honor legacySticky entries without mutating maps", text.contains("CONTENT_DryLegacy"))
        assertEquals("Dry run must not overwrite existing activatedAutomationIds", listOf("existing-auto"), PromptInjectionTransformer.getLastActivatedAutomationIds(scope))
        assertTrue("Dry run must not mutate stickyRecords", stickyRecs.containsKey(eTimed.id) && !stickyRecs.containsKey(eLegacy.id))
        assertTrue("Dry run must not mutate cooldownRecords", cooldownRecs.isEmpty())
    }

    @Test
    fun `WorldInfoTimedEffectsStore shares process-wide ioLock across separate instances`() {
        val dir = createTempDirectory("wi-concurrent-lock-test").toFile()
        try {
            val id = Uuid.random()
            val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
            val threads = (1..4).map { idx ->
                Thread {
                    val store = WorldInfoTimedEffectsStore(dir)
                    runCatching {
                        repeat(25) { iter ->
                            store.saveFull(
                                scopeKey = "a1:c-shared",
                                sticky = mapOf(id to (iter + 1)),
                                cooldown = emptyMap(),
                                delay = emptyMap(),
                                stickyRecords = mapOf(id to TimedEffectRecord(start = iter, end = iter + 3)),
                                cooldownRecords = emptyMap(),
                            )
                            val loaded = store.loadFull("a1:c-shared")
                            assertTrue("Loaded stickyRecords must remain valid under concurrent multi-instance writes", loaded.stickyRecords.containsKey(id))
                            store.cloneScope("a1:c-shared", "a1:c-clone-$idx")
                        }
                    }.onFailure { errors.add(it) }
                }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join() }
            assertTrue("Expected zero concurrency errors across separate store instances, got: $errors", errors.isEmpty())
            val finalStore = WorldInfoTimedEffectsStore(dir)
            val snap = finalStore.loadFull("a1:c-shared")
            assertTrue(snap.stickyRecords.containsKey(id))
            val cloned = finalStore.loadFull("a1:c-clone-1")
            assertTrue(cloned.stickyRecords.containsKey(id))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `clearScope wipes both memory and disk trackers and getTimedEffect falls back to records`() {
        val dir = createTempDirectory("wi-clear-scope-test").toFile()
        try {
            val store = WorldInfoTimedEffectsStore(dir)
            val scope = "a-clear:conv-77"
            val id = Uuid.random()
            store.saveFull(
                scopeKey = scope,
                sticky = emptyMap(),
                cooldown = emptyMap(),
                delay = emptyMap(),
                stickyRecords = mapOf(id to TimedEffectRecord(start = 2, end = 6, protected = false)),
                cooldownRecords = emptyMap(),
            )
            PromptInjectionTransformer.resetTimedEffectsMemoryForTest()
            PromptInjectionTransformer.attachTimedEffectsStore(store)
            PromptInjectionTransformer.recordActivatedAutomationIds(scope, listOf("auto-77"))

            // record-only 快照下 getTimedEffect 仍应返回派生剩余轮数 4
            assertEquals(4, PromptInjectionTransformer.getTimedEffect(scope, id, "sticky"))

            // clearScope 一站式清理内存（含 automationIds）与磁盘文件
            PromptInjectionTransformer.clearScope(scope)
            assertEquals(0, PromptInjectionTransformer.getTimedEffect(scope, id, "sticky"))
            assertTrue(PromptInjectionTransformer.getLastActivatedAutomationIds(scope).isEmpty())
            assertTrue(store.loadFull(scope).isEmpty())
        } finally {
            PromptInjectionTransformer.attachTimedEffectsStore(null)
            PromptInjectionTransformer.resetTimedEffectsMemoryForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `parseRegexFromString rejects duplicate regex flags like upstream JS RegExp`() {
        assertFalse(
            "Duplicate flags /dragon/gg must not compile as regex matching 'dragon'",
            keyMatches("/dragon/gg", "a dragon appears", useRegex = false, caseSensitive = true, matchWholeWords = false),
        )
        assertFalse(
            "Duplicate flags /phoenix/ii must not compile as regex matching 'PHOENIX'",
            keyMatches("/phoenix/ii", "PHOENIX rises", useRegex = false, caseSensitive = true, matchWholeWords = false),
        )
        assertTrue(
            "Duplicate flags /dragon/gg must fall back to literal plaintext match",
            keyMatches("/dragon/gg", "literal /dragon/gg token", useRegex = false, caseSensitive = true, matchWholeWords = false),
        )
    }

    @Test
    fun `matchPersonaDescription scans personaDescription even when assistant tavernData is null`() {
        val entry = wiEntry(
            name = "PersonaEntry",
            keywords = listOf("starweaver"),
            content = "PERSONA_LORE",
        ).copy(matchPersonaDescription = true)
        val book = Lorebook(id = Uuid.random(), name = "GlobalBook", entries = listOf(entry), enabled = true)
        val assistant = Assistant(id = Uuid.random(), name = "PlainAssistant", lorebookIds = setOf(book.id), tavernData = null)

        val injections = collectInjections(
            messages = listOf(UIMessage.user("hello there")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            personaDescription = "The user is a legendary starweaver.",
        )

        assertTrue(
            "Entry with matchPersonaDescription=true must activate even when assistant.tavernData is null",
            injections.any { it.content == "PERSONA_LORE" },
        )
    }

    @Test
    fun `WORLD_INFO regex clearing entry content to empty skips prompt injection like upstream world-info js`() {
        val entry = wiEntry(
            name = "RedactedEntry",
            keywords = listOf("secret"),
            content = "DROP_ME",
            position = InjectionPosition.BEFORE_CHARACTER,
        )
        val book = Lorebook(id = Uuid.random(), name = "Book", entries = listOf(entry), enabled = true)
        val assistant = Assistant(id = Uuid.random(), name = "Char", lorebookIds = setOf(book.id))
        val stripScript = RegexScript(
            scriptName = "strip-wi",
            findRegex = "DROP_ME",
            replaceString = "",
            placement = listOf(RegexPlacement.WORLD_INFO),
            promptOnly = true,
            disabled = false,
        )

        val result = transformMessages(
            messages = listOf(UIMessage.user("tell me the secret")),
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
            regexScripts = listOf(stripScript),
        )

        assertFalse(
            "Empty post-regex World Info entry must not inject an empty synthetic system message",
            result.any { it.isSynthetic && it.toText().isEmpty() },
        )
    }
}

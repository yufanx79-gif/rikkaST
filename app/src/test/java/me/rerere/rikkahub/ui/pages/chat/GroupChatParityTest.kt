package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.GroupChat
import me.rerere.rikkahub.data.model.GroupGenerationMode
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.TavernBookEntry
import me.rerere.rikkahub.data.model.TavernCharacterData
import me.rerere.rikkahub.data.model.TavernEmbeddedBook
import me.rerere.rikkahub.ui.components.ai.ChatBlurPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Dim 6 群聊引擎对齐回归测试（角色卡拼接、内嵌书/外置书完整聚合、底栏临界低内存透明度）。
 */
class GroupChatParityTest {

    @Test
    fun `buildGenerationSpeaker escapes dollar and backslash in member name during char macro replacement`() {
        val alice = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000101"),
            name = "Dr. \$1\\Zero",
            tavernData = TavernCharacterData(
                name = "Dr. \$1\\Zero",
                description = "{{char}} leads the lab.",
            ),
        )
        val bob = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000102"),
            name = "Bob",
            tavernData = TavernCharacterData(
                name = "Bob",
                description = "{{char}} assists.",
            ),
        )
        val gc = GroupChat(
            name = "Lab",
            memberIds = listOf(alice.id, bob.id),
            generationMode = GroupGenerationMode.APPEND,
        )
        val merged = buildGenerationSpeaker(gc, listOf(alice, bob), alice)
        assertEquals("Dr. \$1\\Zero leads the lab.\nBob assists.", merged.tavernData?.description)
    }

    @Test
    fun `buildGenerationSpeaker prepends START marker to mesExample when missing`() {
        val alice = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000103"),
            name = "Alice",
            tavernData = TavernCharacterData(
                name = "Alice",
                mesExample = "{{char}}: Hi!",
            ),
        )
        val bob = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000104"),
            name = "Bob",
            tavernData = TavernCharacterData(
                name = "Bob",
                mesExample = "<START>\n{{char}}: Yo!",
            ),
        )
        val gc = GroupChat(
            name = "Party",
            memberIds = listOf(alice.id, bob.id),
            generationMode = GroupGenerationMode.APPEND,
        )
        val merged = buildGenerationSpeaker(gc, listOf(alice, bob), alice)
        assertEquals("<START>\nAlice: Hi!\n<START>\nBob: Yo!", merged.tavernData?.mesExample)
    }

    @Test
    fun `buildGenerationSpeaker includes forced muted speaker in APPEND mode while excluding other muted members`() {
        val mutedSpeaker = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000105"),
            name = "MutedSpeaker",
            tavernData = TavernCharacterData(name = "MutedSpeaker", description = "{{char}} is muted but forced."),
        )
        val activeMember = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000106"),
            name = "Active",
            tavernData = TavernCharacterData(name = "Active", description = "{{char}} is active."),
        )
        val otherMuted = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000107"),
            name = "OtherMuted",
            tavernData = TavernCharacterData(name = "OtherMuted", description = "{{char}} stays excluded."),
        )
        val gc = GroupChat(
            name = "Party",
            memberIds = listOf(mutedSpeaker.id, activeMember.id, otherMuted.id),
            disabledMemberIds = listOf(mutedSpeaker.id, otherMuted.id),
            generationMode = GroupGenerationMode.APPEND,
        )
        val merged = buildGenerationSpeaker(gc, listOf(mutedSpeaker, activeMember, otherMuted), mutedSpeaker)
        assertEquals(
            "MutedSpeaker is muted but forced.\nActive is active.",
            merged.tavernData?.description,
        )
    }

    @Test
    fun `buildGenerationSpeaker aggregates lorebookIds and embeddedBook even when speaker tavernData is null`() {
        val lbBob = Uuid.parse("00000000-0000-0000-0000-000000000201")
        val plainSpeaker = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000108"),
            name = "Plain",
            tavernData = null,
        )
        val richBob = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000109"),
            name = "Bob",
            lorebookIds = setOf(lbBob),
            tavernData = TavernCharacterData(
                name = "Bob",
                description = "{{char}} carries lore.",
                embeddedBook = TavernEmbeddedBook(
                    name = "BobBook",
                    entries = listOf(
                        TavernBookEntry(id = 1, keys = listOf("sword"), content = "Ancient blade"),
                    ),
                ),
            ),
        )
        val gc = GroupChat(
            name = "Party",
            memberIds = listOf(plainSpeaker.id, richBob.id),
            generationMode = GroupGenerationMode.APPEND,
        )
        val merged = buildGenerationSpeaker(gc, listOf(plainSpeaker, richBob), plainSpeaker)
        assertTrue(merged.lorebookIds.contains(lbBob))
        assertEquals("Bob carries lore.", merged.tavernData?.description)
        assertNotNull(merged.tavernData?.embeddedBook)
        assertEquals(1, merged.tavernData?.embeddedBook?.entries?.size)
        assertEquals("Ancient blade", merged.tavernData?.embeddedBook?.entries?.first()?.content)
    }

    @Test
    fun `buildGenerationSpeaker merges embeddedBook entries with 5-tuple dedup speaker priority and matches external lorebooks`() {
        val extAliceBookId = Uuid.parse("00000000-0000-0000-0000-000000000301")
        val extBobBookId = Uuid.parse("00000000-0000-0000-0000-000000000302")
        val disabledExtBookId = Uuid.parse("00000000-0000-0000-0000-000000000303")
        val mutedMemberBookId = Uuid.parse("00000000-0000-0000-0000-000000000304")

        val allLorebooks = listOf(
            Lorebook(id = extAliceBookId, name = "Alice Lore", enabled = true, isCharacterBook = true),
            Lorebook(id = extBobBookId, name = "bob lore", enabled = true, isCharacterBook = true),
            Lorebook(id = disabledExtBookId, name = "Bob Lore", enabled = false, isCharacterBook = true),
            Lorebook(id = mutedMemberBookId, name = "Carol Lore", enabled = true, isCharacterBook = true),
        )

        val alice = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000110"),
            name = "Alice",
            tavernData = TavernCharacterData(
                name = "Alice",
                embeddedBook = TavernEmbeddedBook(
                    name = "Alice Lore",
                    entries = listOf(
                        // 同内容同键：speaker (Alice) 应优先保留 comment="Alice priority"
                        TavernBookEntry(
                            id = 7,
                            keys = listOf("magic"),
                            secondaryKeys = listOf("fire"),
                            comment = "Alice priority",
                            content = "Shared template",
                            position = 1,
                            depth = 4,
                            priority = 200,
                        ),
                    ),
                ),
            ),
        )
        val bob = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000111"),
            name = "Bob",
            tavernData = TavernCharacterData(
                name = "Bob",
                embeddedBook = TavernEmbeddedBook(
                    name = "BOB LORE",
                    entries = listOf(
                        // 完全同 5 元组 -> 去重，保留 Alice 的版本
                        TavernBookEntry(
                            id = 7,
                            keys = listOf("magic"),
                            secondaryKeys = listOf("fire"),
                            comment = "Bob duplicate",
                            content = "Shared template",
                            position = 1,
                            depth = 4,
                            priority = 50,
                        ),
                        // 同 content 但不同 keys -> 绝不可误去重（Arch 10 要求）
                        TavernBookEntry(
                            id = 7,
                            keys = listOf("alchemy"),
                            secondaryKeys = listOf("fire"),
                            comment = "Bob distinct key",
                            content = "Shared template",
                            position = 1,
                            depth = 4,
                            priority = 80,
                        ),
                    ),
                ),
            ),
        )
        val carolMuted = Assistant(
            id = Uuid.parse("00000000-0000-0000-0000-000000000112"),
            name = "Carol",
            tavernData = TavernCharacterData(
                name = "Carol",
                embeddedBook = TavernEmbeddedBook(
                    name = "Carol Lore",
                    entries = listOf(
                        TavernBookEntry(id = 0, keys = listOf("stealth"), content = "Shadow arts"),
                    ),
                ),
            ),
        )

        // APPEND 模式：仅 Alice + Bob（不含禁言 Carol）
        val gcAppend = GroupChat(
            name = "Guild",
            memberIds = listOf(alice.id, bob.id, carolMuted.id),
            disabledMemberIds = listOf(carolMuted.id),
            generationMode = GroupGenerationMode.APPEND,
        )
        val mergedAppend = buildGenerationSpeaker(gcAppend, listOf(alice, bob, carolMuted), alice, allLorebooks)
        assertTrue(extAliceBookId in mergedAppend.lorebookIds)
        assertTrue(extBobBookId in mergedAppend.lorebookIds)
        assertFalse("未启用的同名世界书不应聚合", disabledExtBookId in mergedAppend.lorebookIds)
        assertFalse("APPEND 模式不应聚合禁言成员的同名世界书", mutedMemberBookId in mergedAppend.lorebookIds)

        val entriesAppend = mergedAppend.tavernData?.embeddedBook?.entries
        assertNotNull(entriesAppend)
        assertEquals(2, entriesAppend!!.size)
        assertEquals(listOf(0, 1), entriesAppend.map { it.id })
        assertEquals("Alice priority", entriesAppend[0].comment)
        assertEquals("Bob distinct key", entriesAppend[1].comment)

        // APPEND_DISABLED 模式：应包含禁言 Carol 的内嵌书与外置同名书
        val gcAppendDisabled = gcAppend.copy(generationMode = GroupGenerationMode.APPEND_DISABLED)
        val mergedDisabled = buildGenerationSpeaker(gcAppendDisabled, listOf(alice, bob, carolMuted), alice, allLorebooks)
        assertTrue(mutedMemberBookId in mergedDisabled.lorebookIds)
        val entriesDisabled = mergedDisabled.tavernData?.embeddedBook?.entries!!
        assertEquals(3, entriesDisabled.size)
        assertEquals(listOf(0, 1, 2), entriesDisabled.map { it.id })
        assertEquals("Shadow arts", entriesDisabled[2].content)
    }

    @Test
    fun `resolveGroupBottomBarSurfaceStyle matches topBar critical low-memory degradation`() {
        val blurNormal = resolveGroupBottomBarSurfaceStyle(enableBlurEffect = true, isMemoryCritical = false)
        assertEquals(0.0f, blurNormal.alpha, 0.0001f)
        assertEquals(0, blurNormal.tonalElevationDp)
        assertEquals(0, blurNormal.shadowElevationDp)

        val blurCritical = resolveGroupBottomBarSurfaceStyle(enableBlurEffect = true, isMemoryCritical = true)
        assertEquals(
            ChatBlurPolicy.resolveBlurSurfaceAlpha(enableBlurEffect = true, isFrostedGlass = false, isMemoryCritical = true),
            blurCritical.alpha,
            0.0001f,
        )
        assertEquals(0, blurCritical.tonalElevationDp)
        assertEquals(0, blurCritical.shadowElevationDp)

        val noBlurNormal = resolveGroupBottomBarSurfaceStyle(enableBlurEffect = false, isMemoryCritical = false)
        assertEquals(1.0f, noBlurNormal.alpha, 0.0001f)
        assertEquals(2, noBlurNormal.tonalElevationDp)
        assertEquals(4, noBlurNormal.shadowElevationDp)

        val noBlurCritical = resolveGroupBottomBarSurfaceStyle(enableBlurEffect = false, isMemoryCritical = true)
        assertEquals(1.0f, noBlurCritical.alpha, 0.0001f)
        assertEquals(2, noBlurCritical.tonalElevationDp)
        assertEquals(4, noBlurCritical.shadowElevationDp)
    }
}

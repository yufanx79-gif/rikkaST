package me.rerere.rikkahub.data.st.preview

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 12-marker 全量底层打通后的安全契约回归测试：
 * 所有 12 个标准 SillyTavern marker（含 nsfw、enhanceDefinitions、worldInfoBefore、worldInfoAfter、jailbreak）
 * 均已接入统一 slotMap 与双向 prompt_order，不再存在被锁死的锚定 marker。
 */
class AnchoredMarkerSafetyTest {

    @Test
    fun all12StandardMarkersAreUnlockedAfterFullWiring() {
        assertTrue(ST_ANCHORED_MARKERS.isEmpty())
        assertTrue(ST_RELATIVE_ANCHORED_MARKERS.isEmpty())
        val all12 = listOf(
            "main", "worldInfoBefore", "personaDescription", "charDescription",
            "charPersonality", "scenario", "enhanceDefinitions", "nsfw",
            "worldInfoAfter", "dialogueExamples", "chatHistory", "jailbreak",
        )
        for (marker in all12) {
            assertNull("marker=$marker 已全量打通，不应返回不可拖动原因", anchoredMarkerReason(marker))
        }
    }
}

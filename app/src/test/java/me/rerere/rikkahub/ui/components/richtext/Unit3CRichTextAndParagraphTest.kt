package me.rerere.rikkahub.ui.components.richtext

import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.splitAssistantSegments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class Unit3CRichTextAndParagraphTest {

    @Test
    fun richTextEngineSwitchDefaultsToOffToAvoidTavernConflicts() {
        val defaults = DisplaySetting()
        assertFalse("Rich text engine must default to OFF", defaults.enableRichTextEngine)
    }

    @Test
    fun splitAssistantSegmentsPreservesBracketDisplayMathBlockWithBlankLines() {
        val text = """
            前一段正文

            \[
            a^2 + b^2 = c^2

            E = mc^2
            \]

            后一段正文
        """.trimIndent()
        val segments = splitAssistantSegments(text)
        assertEquals(3, segments.size)
        assertEquals("前一段正文", segments[0])
        assertEquals("\\[\na^2 + b^2 = c^2\n\nE = mc^2\n\\]", segments[1])
        assertEquals("后一段正文", segments[2])
    }

    @Test
    fun splitAssistantSegmentsKeepsTwoSpaceListContinuationAttached() {
        val text = """
            - 第一条列表项

              这是两空格缩进的续行段落

            独立正文段落
        """.trimIndent()
        val segments = splitAssistantSegments(text)
        assertEquals(2, segments.size)
        assertEquals("- 第一条列表项\n\n  这是两空格缩进的续行段落", segments[0])
        assertEquals("独立正文段落", segments[1])
    }

    @Test
    fun splitAssistantSegmentsStillMergesConsecutiveListItemsAndHeadingWithBody() {
        val text = """
            ## 小节标题

            标题正文

            1. 第一项

            2. 第二项
        """.trimIndent()
        val segments = splitAssistantSegments(text)
        assertEquals(2, segments.size)
        assertEquals("## 小节标题\n\n标题正文", segments[0])
        assertEquals("1. 第一项\n\n2. 第二项", segments[1])
    }
}

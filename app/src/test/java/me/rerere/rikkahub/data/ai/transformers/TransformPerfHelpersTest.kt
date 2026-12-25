package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.InstructTemplate
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Test

class TransformPerfHelpersTest {

    @Test
    fun computeMaxWorldInfoScanDepthRespectsConstantExcludeAndMinActivations() {
        val constantEntry = PromptInjection.RegexInjection(
            name = "const",
            content = "c",
            constantActive = true,
            enabled = true,
        )
        assertEquals(
            0,
            computeMaxWorldInfoScanDepth(
                entries = listOf(constantEntry),
                totalRealMessages = 20,
                worldInfoDepth = 4,
                worldInfoMinActivations = 0,
                worldInfoMinActivationsDepthMax = 0,
            ),
        )

        val normalEntry = PromptInjection.RegexInjection(
            name = "norm",
            content = "n",
            keywords = listOf("hi"),
            scanDepth = null,
            enabled = true,
        )
        assertEquals(
            4,
            computeMaxWorldInfoScanDepth(
                entries = listOf(constantEntry, normalEntry),
                totalRealMessages = 20,
                worldInfoDepth = 4,
                worldInfoMinActivations = 0,
                worldInfoMinActivationsDepthMax = 0,
            ),
        )

        val deepEntry = normalEntry.copy(name = "deep", scanDepth = 7)
        assertEquals(
            7,
            computeMaxWorldInfoScanDepth(
                entries = listOf(normalEntry, deepEntry),
                totalRealMessages = 20,
                worldInfoDepth = 2,
                worldInfoMinActivations = 0,
                worldInfoMinActivationsDepthMax = 0,
            ),
        )

        val excludeConstant = constantEntry.copy(excludeKeys = listOf("stop"))
        assertEquals(
            2,
            computeMaxWorldInfoScanDepth(
                entries = listOf(excludeConstant),
                totalRealMessages = 20,
                worldInfoDepth = 2,
                worldInfoMinActivations = 0,
                worldInfoMinActivationsDepthMax = 0,
            ),
        )

        assertEquals(
            12,
            computeMaxWorldInfoScanDepth(
                entries = listOf(normalEntry),
                totalRealMessages = 20,
                worldInfoDepth = 2,
                worldInfoMinActivations = 3,
                worldInfoMinActivationsDepthMax = 12,
            ),
        )
    }

    @Test
    fun instructFormattingMemoizesPureMacrosButReEvaluatesStatefulAndRandomMacros() {
        val pureTemplate = InstructTemplate(
            enabled = true,
            macro = true,
            wrap = false,
            inputSequence = "[{{char}}]",
            outputSequence = "[{{user}}]",
        )
        val messages = listOf(
            UIMessage.user("u1"),
            UIMessage.assistant("a1"),
            UIMessage.user("u2"),
            UIMessage.assistant("a2"),
            UIMessage.user("u3"),
            UIMessage.assistant("a3"),
        )
        var pureCalls = 0
        val outPure = applyInstructFormatting(messages, pureTemplate, "Alice", "Bob") { raw ->
            pureCalls++
            raw.replace("{{char}}", "Bob").replace("{{user}}", "Alice")
        }
        assertEquals(2, pureCalls)
        assertEquals("[Bob]u3", outPure[4].toText())
        assertEquals("[Alice]a3", outPure[5].toText())

        val randomTemplate = pureTemplate.copy(inputSequence = "[{{random:1,2,3}}]", outputSequence = "")
        var randomCalls = 0
        val outRand = applyInstructFormatting(messages, randomTemplate, "Alice", "Bob") {
            randomCalls++
            "[$randomCalls]"
        }
        assertEquals(3, randomCalls)
        assertEquals("[1]u1", outRand[0].toText())
        assertEquals("[2]u2", outRand[2].toText())
        assertEquals("[3]u3", outRand[4].toText())
    }
}

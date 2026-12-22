package me.rerere.rikkahub.ui.components.message

import java.io.File
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.RegexScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归守卫：用户发送短消息（如视频里的「喵喵喵喵」）后 1 秒内不得闪现
 * 「正在应用显示正则与预设排版规则…」占位提示。
 */
class StRegexedTextUserSendGuardTest {

    private fun src(rel: String): String {
        val f = listOf(
            File(rel),
            File("app/$rel"),
            File("../$rel"),
            File("../app/$rel"),
        ).firstOrNull { it.isFile }
            ?: error("找不到 $rel（cwd=${File(".").absolutePath}）")
        return f.readText()
    }

    private fun codeLines(source: String): List<String> =
        source.lines().filter {
            val t = it.trim()
            !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*")
        }

    @Test
    fun `user role is never treated as loading while assistant and other roles keep loading state`() {
        assertFalse(shouldTreatMessageAsLoading(MessageRole.USER, loading = true))
        assertFalse(shouldTreatMessageAsLoading(MessageRole.USER, loading = false))
        assertTrue(shouldTreatMessageAsLoading(MessageRole.ASSISTANT, loading = true))
        assertFalse(shouldTreatMessageAsLoading(MessageRole.ASSISTANT, loading = false))
        assertTrue(shouldTreatMessageAsLoading(MessageRole.SYSTEM, loading = true))
        assertTrue(shouldTreatMessageAsLoading(MessageRole.TOOL, loading = true))
    }

    @Test
    fun `short newly sent user message takes sync regex path with no formatter roundtrip`() {
        StRegexTextCache.clear()
        val msg = "喵喵喵喵"
        val effectiveLoading = shouldTreatMessageAsLoading(MessageRole.USER, loading = true)
        val needsFormatter = shouldInvokeWebViewMessageFormatter(msg)
        assertFalse(needsFormatter)
        assertTrue(ChatPerfPolicies.shouldRunRegexSync(msg.length, needsFormatter, loading = effectiveLoading))

        val scripts = listOf(
            RegexScript(
                id = "u1",
                scriptName = "demo",
                findRegex = "/喵/g",
                replaceString = "喵",
                placement = listOf(RegexPlacement.USER_INPUT),
                disabled = false,
                markdownOnly = true,
                promptOnly = false,
            ),
        )
        val rendered = computeStRegexedText(
            rawInputText = msg,
            scripts = scripts,
            assistant = null,
            scope = AssistantAffectScope.USER,
            placement = RegexPlacement.USER_INPUT,
            depth = 0,
        )
        assertEquals("喵喵喵喵", rendered)
        StRegexTextCache.clear()
    }

    @Test
    fun `runtime call sites wire loading guard, cold-start delay guard, drag consume, and v6 migration`() {
        val chatMessage = codeLines(src("app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt"))
        assertTrue(
            "ChatMessage 必须把 shouldTreatMessageAsLoading(message.role, loading) 传入 MessagePartsBlock",
            chatMessage.any { it.contains("loading = shouldTreatMessageAsLoading(message.role, loading),") },
        )

        val stRegexed = codeLines(src("app/src/main/java/me/rerere/rikkahub/ui/components/message/StRegexedText.kt"))
        assertTrue(
            "StRegexedText 仅应在已有渲染结果后的流式更新中施加节流延迟",
            stRegexed.any { it.contains("if (loading && lastRenderedHolder.value != null)") },
        )

        val reasoningPicker = codeLines(src("app/src/main/java/me/rerere/rikkahub/ui/components/ai/ReasoningPicker.kt"))
        assertTrue(
            "ReasoningSlider.onHorizontalDrag 必须调用 change.consume() 防止外层手势抢占",
            reasoningPicker.any { it.trim() == "change.consume()" },
        )

        val prefsStore = codeLines(src("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt"))
        assertTrue(
            "PreferencesStore 必须注册 PreferenceStoreV6Migration()",
            prefsStore.any { it.trim() == "PreferenceStoreV6Migration()," },
        )

        val migrator = codeLines(src("app/src/main/java/me/rerere/rikkahub/data/datastore/migration/SettingsJsonMigrator.kt"))
        assertTrue(
            "SettingsJsonMigrator 必须在恢复备份时执行 backfillGeminiHeliumModels",
            migrator.any { it.contains("backfillGeminiHeliumModels(") },
        )
    }
}

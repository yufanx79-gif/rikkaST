package me.rerere.rikkahub.data.st.preset

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ToolChoice
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpresetCompatParityTest {

    @Test
    fun `applyFinalRequestProcessing prefers webViewRunner, preserves execute while updating tool schema, pairs tool_calls and clears reasoning_effort`() = runBlocking {
        var executed = false
        val originalTool = Tool(
            name = "soliumbra_reply",
            description = "old desc",
            parameters = { InputSchema.Obj(properties = JsonObject(emptyMap())) },
            execute = {
                executed = true
                listOf(UIMessagePart.Text("ok"))
            },
        )
        val frp = StSpresetFinalRequestProcessing(enabled = true, script = "({ request }) => request")
        val wvResponse = """
            {
              "messages": [
                {"role": "system", "content": "sys"},
                {"role": "assistant", "content": "", "tool_calls": [
                  {
                    "id": "call_1",
                    "type": "function",
                    "function": {"name": "soliumbra_reply", "arguments": "{\"game_content\":\"hi\"}"},
                    "extra_content": {"google": {"thought_signature": "sig-abc"}}
                  }
                ]},
                {"role": "tool", "tool_call_id": "call_1", "name": "soliumbra_reply", "content": "done"},
                {"role": "user", "content": "next"}
              ],
              "tools": [
                {
                  "type": "function",
                  "function": {
                    "name": "soliumbra_reply",
                    "description": "new dynamic desc",
                    "parameters": {
                      "type": "object",
                      "properties": {"game_content": {"type": "string"}},
                      "required": ["game_content"]
                    }
                  }
                }
              ],
              "tool_choice": {"type": "function", "function": {"name": "soliumbra_reply"}},
              "__hasReasoningEffort": false
            }
        """.trimIndent()

        var webViewCalled = false
        val result = SpresetCompat.applyFinalRequestProcessing(
            messages = listOf(UIMessage.user("hello")),
            tools = listOf(originalTool),
            p = frp,
            reasoningEffort = "high",
            webViewRunner = { _, _ ->
                webViewCalled = true
                wvResponse
            },
        )

        assertTrue(webViewCalled)
        assertNotNull(result)
        val r = result!!
        assertEquals(ToolChoice.REQUIRED, r.toolChoice)
        assertEquals("soliumbra_reply", r.forcedToolName)
        assertTrue(r.clearReasoningEffort)

        val updatedTool = r.tools.single()
        assertEquals("new dynamic desc", updatedTool.description)
        assertTrue((updatedTool.parameters() as InputSchema.Obj).properties.containsKey("game_content"))
        val execRes = updatedTool.execute(buildJsonObject {})
        assertTrue(executed)
        assertEquals("ok", (execRes.single() as UIMessagePart.Text).text)

        val assistantMsg = r.messages.first { it.role == MessageRole.ASSISTANT }
        val toolPart = assistantMsg.parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("soliumbra_reply", toolPart.toolName)
        assertEquals("done", toolPart.output.single().let { (it as UIMessagePart.Text).text })
        assertEquals("sig-abc", toolPart.metadataAs<GoogleThoughtMetadata>()?.thoughtSignature)
    }

    @Test
    fun `applyFinalRequestProcessing falls back to QuickJS when webViewRunner returns error`() = runBlocking {
        val frp = StSpresetFinalRequestProcessing(
            enabled = true,
            script = """
                ({ request }) => {
                  request.messages.push({ role: 'user', content: 'from-quickjs' });
                  delete request.reasoning_effort;
                  return request;
                }
            """.trimIndent(),
        )
        val result = SpresetCompat.applyFinalRequestProcessing(
            messages = listOf(UIMessage.user("seed")),
            tools = emptyList(),
            p = frp,
            reasoningEffort = "medium",
            webViewRunner = { _, _ -> """{"__rikkaError":"boom"}""" },
        )
        assertNotNull(result)
        val r = result!!
        assertTrue(r.clearReasoningEffort)
        assertTrue(r.messages.any { m -> m.parts.filterIsInstance<UIMessagePart.Text>().any { it.text == "from-quickjs" } })
    }
}

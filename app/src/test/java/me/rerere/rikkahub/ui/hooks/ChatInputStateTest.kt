package me.rerere.rikkahub.ui.hooks

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class ChatInputStateTest {
    private fun editing(parts: List<UIMessagePart>) = ChatInputState().apply {
        editingMessage = Uuid.random()
        setContents(parts)
    }

    @Test
    fun `reasoning and text message allows editing reasoning in place`() {
        val reasoning = UIMessagePart.Reasoning("old thought")
        val state = editing(listOf(reasoning, UIMessagePart.Text("answer")))

        assertNotNull(state.editingReasoning)
        assertEquals(emptyList<UIMessagePart>(), state.messageContent)

        state.editingReasoning!!.setTextAndPlaceCursorAtEnd("new thought")
        state.textContent.setTextAndPlaceCursorAtEnd("new answer")

        assertEquals(
            listOf(reasoning.copy(reasoning = "new thought"), UIMessagePart.Text("new answer")),
            state.getContents(),
        )
    }

    @Test
    fun `blank reasoning is dropped`() {
        val state = editing(listOf(UIMessagePart.Reasoning("old thought"), UIMessagePart.Text("answer")))

        state.editingReasoning!!.setTextAndPlaceCursorAtEnd("  ")

        assertEquals(listOf(UIMessagePart.Text("answer")), state.getContents())
    }

    @Test
    fun `signed reasoning is not editable and kept as is`() {
        val reasoning = UIMessagePart.Reasoning(
            reasoning = "thought",
            metadata = buildJsonObject { put("signature", JsonPrimitive("sig")) },
        )
        val state = editing(listOf(reasoning, UIMessagePart.Text("answer")))

        assertNull(state.editingReasoning)
        state.textContent.setTextAndPlaceCursorAtEnd("new answer")

        assertEquals(listOf(reasoning, UIMessagePart.Text("new answer")), state.getContents())
    }

    @Test
    fun `message with other parts is not editable`() {
        val state = editing(
            listOf(
                UIMessagePart.Reasoning("thought"),
                UIMessagePart.Text("answer"),
                UIMessagePart.Image("file:///image.png"),
            )
        )

        assertNull(state.editingReasoning)
    }

    @Test
    fun `clear input resets reasoning editing`() {
        val state = editing(listOf(UIMessagePart.Reasoning("thought"), UIMessagePart.Text("answer")))

        state.clearInput()

        assertNull(state.editingReasoning)
    }

    @Test
    fun `exitEditing keeps new text and added attachments while dropping original attachments`() {
        val originalImage = UIMessagePart.Image("file:///original.png")
        val addedImage = UIMessagePart.Image("file:///added.png")
        val state = editing(listOf(UIMessagePart.Text("old"), originalImage))

        state.setMessageText("new draft")
        state.messageContent = state.messageContent + addedImage
        state.exitEditing()

        assertNull(state.editingMessage)
        assertNull(state.editingReasoning)
        assertEquals("new draft", state.textContent.text.toString())
        assertEquals(listOf(addedImage), state.messageContent)
        assertEquals(true, state.shouldDeleteFileOnRemove(addedImage))
        assertEquals(false, state.toDraft().editingMessageId != null)
    }

    @Test
    fun `toDraft and restoreDraft preserve text attachments and editable reasoning`() {
        val reasoning = UIMessagePart.Reasoning("thought")
        val state = editing(listOf(reasoning, UIMessagePart.Text("answer")))
        val id = state.editingMessage
        state.editingReasoning!!.setTextAndPlaceCursorAtEnd("edited thought")
        state.setMessageText("edited answer")

        val draft = state.toDraft()
        val restored = ChatInputState().apply { restoreDraft(draft) }

        assertEquals(id, restored.editingMessage)
        assertEquals("edited answer", restored.textContent.text.toString())
        assertEquals("edited thought", restored.editingReasoning?.text?.toString())
        assertEquals(draft, restored.toDraft())
    }
}

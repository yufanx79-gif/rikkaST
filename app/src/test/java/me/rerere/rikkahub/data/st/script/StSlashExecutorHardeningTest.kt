package me.rerere.rikkahub.data.st.script

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StSlashExecutorHardeningTest {

    @Test
    fun `execute rethrows CancellationException instead of swallowing it`() {
        val host = object : StSlashHost {
            override val chatKey: String? = null
            override fun echo(text: String, title: String?): String? {
                throw CancellationException("cancelled by lifecycle")
            }
            override fun varOp(cmd: String, name: String, value: String): String? = null
            override fun insertMessage(role: me.rerere.ai.core.MessageRole, text: String, name: String?, at: Int?): String? = null
            override fun trigger(): String? = null
            override fun continueGen(prompt: String): String? = null
            override fun impersonate(prompt: String): String? = null
            override fun sysgen(prompt: String, name: String?, at: Int?, trim: Boolean): String? = null
            override fun gen(prompt: String, asRole: String, lock: Boolean, length: Int, name: String?, trim: Boolean): String? = null
            override fun persona(name: String, mode: String): String? = null
            override fun renameChar(name: String): String? = null
            override fun js(code: String): String? = null
            override fun tavern(sub: String): String? = null
            override fun hideMessages(value: String, unhide: Boolean, nameFilter: String?): String? = null
            override fun swipe(direction: String, await: Boolean): String? = null
        }
        try {
            StSlashExecutor.execute("/echo hi | /pass SHOULD_NOT_RUN", host)
            fail("Expected CancellationException to propagate")
        } catch (expected: CancellationException) {
            assertEquals("cancelled by lifecycle", expected.message)
        }
    }

    @Test
    fun `debugLogger redacts secret-read and secret-write outputs`() {
        val logs = mutableListOf<String>()
        val prev = StSlashExecutor.debugLogger
        StSlashExecutor.debugLogger = { logs.add(it) }
        try {
            val token = "SUPER_SECRET_TOKEN_XYZ_987"
            StSlashExecutor.execute("/secret-write key=test_k $token", null)
            val readOut = StSlashExecutor.execute("/secret-read key=test_k", null)
            assertEquals(token, readOut)
            assertTrue(logs.any { it.contains("[slash] /secret-read -> [REDACTED]") })
            assertFalse("Secret value must never appear in debugLogger", logs.any { it.contains(token) })
        } finally {
            StSlashExecutor.execute("/secret-delete key=test_k", null)
            StSlashExecutor.debugLogger = prev
        }
    }

    @Test
    fun `fallback JSON outputs properly escape quotes and backslashes`() {
        val weirdName = "doc\"with\\slash"
        val scope = StSlashScope()
        val created = StSlashExecutor.runFallbackExtendedCommand(
            cmd = "profile-create",
            named = mapOf("name" to weirdName),
            unnamed = "",
            pipe = "",
            host = null,
            scope = scope,
        )
        assertEquals(weirdName, created)
        val profileJson = StSlashExecutor.runFallbackExtendedCommand(
            cmd = "profile-get",
            named = mapOf("name" to weirdName),
            unnamed = "",
            pipe = "",
            host = null,
            scope = scope,
        )
        val parsedProfile = Json.parseToJsonElement(profileJson).jsonObject
        assertEquals(weirdName, parsedProfile["name"]?.jsonPrimitive?.content)

        val listJson = StSlashExecutor.runFallbackExtendedCommand("profile-list", emptyMap(), "", "", null, scope)
        val parsedList = Json.parseToJsonElement(listJson).jsonArray.map { it.jsonPrimitive.content }
        assertTrue(weirdName in parsedList)

        StSlashExecutor.runFallbackExtendedCommand("db-add", mapOf("name" to weirdName), "hello", "", null, scope)
        val dbListJson = StSlashExecutor.runFallbackExtendedCommand("db-list", emptyMap(), "", "", null, scope)
        val parsedDb = Json.parseToJsonElement(dbListJson).jsonArray.map { it.jsonPrimitive.content }
        assertTrue(weirdName in parsedDb)
        StSlashExecutor.runFallbackExtendedCommand("db-delete", mapOf("name" to weirdName), "", "", null, scope)
    }

    @Test
    fun `headless tag-add and tag-list are safe under concurrent updates`() {
        val key = "conc_${System.nanoTime()}"
        val threads = (1..8).map { t ->
            Thread {
                for (i in 1..25) {
                    StSlashExecutor.execute("/tag-add name=$key t${t}_$i", null)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        val tags = StSlashExecutor.execute("/tag-list name=$key", null)
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        assertEquals(200, tags.size)
    }
}

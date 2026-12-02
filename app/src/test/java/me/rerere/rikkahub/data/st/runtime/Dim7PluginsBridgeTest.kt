package me.rerere.rikkahub.data.st.runtime

import kotlinx.coroutines.delay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Dim7PluginsBridgeTest {

    @Test
    fun vectorOpAsyncRejectsInjectedOrMalformedReqId() {
        var sinkCalled = false
        val badIds = listOf<String?>(
            null,
            "",
            "abc'); alert(1); //",
            "id with space",
            "id\nnewline",
            "a".repeat(65),
            "vec\u2028bad",
        )
        for (bad in badIds) {
            assertFalse("Must reject $bad", TavernRuntimeManager.isValidVectorReqId(bad))
            val accepted = TavernRuntimeManager.dispatchVectorOpAsync(
                reqId = bad,
                op = "list",
                payloadJson = "{}",
                executor = { _, _ -> """{"ok":true,"data":[]}""" },
                sink = { sinkCalled = true },
            )
            assertFalse("dispatchVectorOpAsync must reject $bad", accepted)
        }
        assertFalse("Sink must never be called for rejected reqIds", sinkCalled)
    }

    @Test
    fun vectorOpAsyncEscapesLineSeparatorsAndDispatchesNonBlocking() {
        val latch = CountDownLatch(1)
        val capturedScript = AtomicReference<String>("")

        val startMs = System.currentTimeMillis()
        val accepted = TavernRuntimeManager.dispatchVectorOpAsync(
            reqId = "vec_1700_1",
            op = "query",
            payloadJson = """{"collectionId":"c1"}""",
            executor = { _, _ ->
                delay(120)
                """{"ok":true,"data":{"text":"line1\u2028line2\u2029\"quoted\""}}"""
            },
            sink = { script ->
                capturedScript.set(script)
                latch.countDown()
            },
        )
        val dispatchElapsed = System.currentTimeMillis() - startMs

        assertTrue("Valid reqId must be accepted", accepted)
        assertTrue("dispatchVectorOpAsync must return immediately without blocking (elapsed=${dispatchElapsed}ms)", dispatchElapsed < 100)
        assertTrue("Async callback must complete within 3s", latch.await(3, TimeUnit.SECONDS))

        val script = capturedScript.get()
        assertTrue(script.contains("window.__rikkaVectorCallback"))
        assertTrue(script.contains("\"vec_1700_1\""))
        assertFalse("Must not contain raw U+2028", script.contains("\u2028"))
        assertFalse("Must not contain raw U+2029", script.contains("\u2029"))
        assertTrue("Must escape U+2028", script.contains("\\u2028"))
        assertTrue("Must escape U+2029", script.contains("\\u2029"))
    }

    @Test
    fun vectorOpAsyncTimeoutReturnsTimeoutErrorWithoutBlockingCaller() {
        val latch = CountDownLatch(1)
        val capturedScript = AtomicReference<String>("")

        val accepted = TavernRuntimeManager.dispatchVectorOpAsync(
            reqId = "vec_timeout_1",
            op = "insert",
            payloadJson = "{}",
            timeoutMs = 80L,
            executor = { _, _ ->
                delay(5_000)
                """{"ok":true}"""
            },
            sink = { script ->
                capturedScript.set(script)
                latch.countDown()
            },
        )

        assertTrue(accepted)
        assertTrue("Timeout callback must fire promptly", latch.await(2, TimeUnit.SECONDS))
        val script = capturedScript.get()
        val match = Regex("""window\.__rikkaVectorCallback\("([^"]+)",\s*("(?:\\.|[^"\\])*")\);""").find(script)
        assertTrue("Callback script must match expected call shape: $script", match != null)
        assertEquals("vec_timeout_1", match!!.groupValues[1])
        val decodedPayload = org.json.JSONArray("[${match.groupValues[2]}]").getString(0)
        val obj = org.json.JSONObject(decodedPayload)
        assertFalse("Timeout JSON must have ok=false", obj.getBoolean("ok"))
        assertEquals("Timeout JSON error must be exact 'vector op timeout'", "vector op timeout", obj.getString("error"))
    }

    @Test
    fun vectorOpAsyncExecutorExceptionReturnsStructuredErrorJson() {
        val latch = CountDownLatch(1)
        val capturedScript = AtomicReference<String>("")

        val accepted = TavernRuntimeManager.dispatchVectorOpAsync(
            reqId = "vec_err_1",
            op = "query",
            payloadJson = "{}",
            executor = { _, _ -> throw IllegalStateException("embedding model missing") },
            sink = { script ->
                capturedScript.set(script)
                latch.countDown()
            },
        )

        assertTrue(accepted)
        assertTrue("Error callback must fire promptly", latch.await(2, TimeUnit.SECONDS))
        val script = capturedScript.get()
        val match = Regex("""window\.__rikkaVectorCallback\("([^"]+)",\s*("(?:\\.|[^"\\])*")\);""").find(script)
        assertTrue("Callback script must match expected shape: $script", match != null)
        assertEquals("vec_err_1", match!!.groupValues[1])
        val decodedPayload = org.json.JSONArray("[${match.groupValues[2]}]").getString(0)
        val obj = org.json.JSONObject(decodedPayload)
        assertFalse("Error JSON must have ok=false", obj.getBoolean("ok"))
        assertEquals("embedding model missing", obj.getString("error"))
    }

    @Test
    fun proguardRulesPreserveJavascriptInterfaceMethods() {
        val proguard = File("proguard-rules.pro").takeIf { it.exists() }
            ?: File("app/proguard-rules.pro")
        assertTrue("proguard-rules.pro must exist", proguard.exists())
        val text = proguard.readText()
        assertTrue(text.contains("@android.webkit.JavascriptInterface <methods>;"))
        assertTrue(text.contains("-keepattributes *Annotation*"))
    }

    @Test
    fun pdfOfflineAssetsExistInVendorLib() {
        val base = File("src/main/assets/st-runtime/vendor/lib").takeIf { it.exists() }
            ?: File("app/src/main/assets/st-runtime/vendor/lib")
        assertTrue("vendor/lib/pdf.min.mjs must exist", File(base, "pdf.min.mjs").exists())
        assertTrue("vendor/lib/pdf.worker.min.mjs must exist", File(base, "pdf.worker.min.mjs").exists())
    }
}

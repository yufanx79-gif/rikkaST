package me.rerere.rikkahub.data.st.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RuntimeLogFileWriterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun recreatesDeletedPrimaryDirectoryAndAppends() {
        val primary = File(tmp.root, "external/missing/files")
        val fallback = File(tmp.root, "internal/files")
        assertFalse(primary.exists())

        val r = RuntimeLogFileWriter.append(primary, fallback, "tavern-runtime.log", 256 * 1024L, "line-1\n")
        assertNotNull(r.file)
        assertFalse(r.usedFallback)
        assertNull(r.error)
        assertEquals("line-1\n", r.file!!.readText(Charsets.UTF_8))

        // Simulate cleaner app deleting the whole parent folder mid-session
        assertTrue(primary.deleteRecursively())
        assertFalse(primary.exists())

        val r2 = RuntimeLogFileWriter.append(primary, fallback, "tavern-runtime.log", 256 * 1024L, "line-2\n")
        assertNotNull(r2.file)
        assertFalse(r2.usedFallback)
        assertEquals("line-2\n", r2.file!!.readText(Charsets.UTF_8))
    }

    @Test
    fun fallsBackToInternalDirWhenPrimaryIsUnavailableOrBlocked() {
        val fallback = File(tmp.root, "internal/files")

        val nullPrimary = RuntimeLogFileWriter.append(null, fallback, "tavern-runtime.log", 256 * 1024L, "null-primary\n")
        assertNotNull(nullPrimary.file)
        assertTrue(nullPrimary.usedFallback)
        assertTrue(nullPrimary.file!!.readText(Charsets.UTF_8).contains("null-primary"))

        // Regular file where directory is expected causes mkdirs/isDirectory failure
        val blockedPrimary = File(tmp.root, "blocked-file").apply { writeText("not-a-dir") }
        val r = RuntimeLogFileWriter.append(blockedPrimary, fallback, "tavern-runtime.log", 256 * 1024L, "fallback-line\n")
        assertNotNull(r.file)
        assertTrue(r.usedFallback)
        assertNotNull(r.error)
        assertEquals(File(fallback, "tavern-runtime.log").absolutePath, r.file!!.absolutePath)
        assertTrue(r.file!!.readText(Charsets.UTF_8).contains("fallback-line"))
    }

    @Test
    fun rotatesFileBeyondMaxBytesPreservingRecentLines() {
        val primary = File(tmp.root, "ext")
        val fallback = File(tmp.root, "int")
        val lines = (1..40).joinToString("") { "entry-$it-" + "x".repeat(20) + "\n" }

        RuntimeLogFileWriter.append(primary, fallback, "tavern-runtime.log", maxBytes = 200L, text = lines)
        val r2 = RuntimeLogFileWriter.append(primary, fallback, "tavern-runtime.log", maxBytes = 200L, text = "final-line\n")
        val content = r2.file!!.readText(Charsets.UTF_8)
        assertTrue(content.length < lines.length)
        assertTrue(content.endsWith("final-line\n"))
        assertFalse(content.startsWith("entry-1-"))
    }

    @Test
    fun resolveExistingPrefersNewestLogFile() {
        val primary = File(tmp.root, "ext").apply { mkdirs() }
        val fallback = File(tmp.root, "int").apply { mkdirs() }
        val pFile = File(primary, "tavern-runtime.log").apply {
            writeText("old\n")
            setLastModified(1_000L)
        }
        val fFile = File(fallback, "tavern-runtime.log").apply {
            writeText("new\n")
            setLastModified(5_000L)
        }
        val (picked, usedFallback) = RuntimeLogFileWriter.resolveExisting(primary, fallback, "tavern-runtime.log")
        assertEquals(fFile.absolutePath, picked?.absolutePath)
        assertTrue(usedFallback)

        pFile.setLastModified(9_000L)
        val (pickedPrimary, usedFallback2) = RuntimeLogFileWriter.resolveExisting(primary, fallback, "tavern-runtime.log")
        assertEquals(pFile.absolutePath, pickedPrimary?.absolutePath)
        assertFalse(usedFallback2)
    }
}

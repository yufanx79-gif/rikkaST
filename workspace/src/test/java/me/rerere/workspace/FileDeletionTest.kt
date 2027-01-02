package me.rerere.workspace

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

class FileDeletionTest {
    @Test
    fun `deleteRecursivelyNoFollow removes symlink without deleting target contents`() {
        val tempRoot = Files.createTempDirectory("file-deletion-test").toFile()
        try {
            val outsideDir = File(tempRoot, "outside").apply { mkdirs() }
            val precious = File(outsideDir, "precious.txt").apply { writeText("keep me") }

            val workspaceDir = File(tempRoot, "workspace").apply { mkdirs() }
            File(workspaceDir, "local.txt").writeText("delete me")
            val link = File(workspaceDir, "escape-link").toPath()
            Files.createSymbolicLink(link, outsideDir.toPath())

            assertTrue(workspaceDir.deleteRecursivelyNoFollow())
            assertFalse(Files.exists(workspaceDir.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertTrue("target dir must survive", outsideDir.isDirectory)
            assertTrue("target file must survive", precious.isFile)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}

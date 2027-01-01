package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Ported from rikkahub 5b0ce000 (#2513):
 * Recursively deletes a file or directory WITHOUT following symlinks (deletes the symlink itself).
 * Prevents workspace shell symlinks pointing to `/sdcard` or shared storage from wiping host files.
 */
fun File.deleteRecursivelyNoFollow(): Boolean {
    val root = toPath()
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult = delete(file)

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = delete(file)

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult = delete(dir)

        private fun delete(path: Path): FileVisitResult {
            try {
                Files.deleteIfExists(path)
            } catch (_: IOException) {
                // Any surviving entry keeps its parent directory alive, reflected by final exists check
            }
            return FileVisitResult.CONTINUE
        }
    })
    return !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
}

package com.classwriter.core.replace

import com.classwriter.core.archive.ArchiveUtils
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

class SafeJarReplacerTest {

    @Test
    fun `replaces jar atomically with verified backup and supports full rollback`(@TempDir tempDir: Path) {
        val backupDir = tempDir.resolve("backups")
        val backupManager = BackupManager(backupDir)
        val replacer = SafeJarReplacer(backupManager)

        val targetJar = tempDir.resolve("app.jar")
        val patchedJar = tempDir.resolve("app.patched.jar")
        val origBytes = "ORIGINAL_JAR_CONTENT_V1".toByteArray()
        val newBytes = "PATCHED_JAR_CONTENT_V2_LONGER".toByteArray()
        Files.write(targetJar, origBytes)
        Files.write(patchedJar, newBytes)

        var hookCalled = false
        val result = replacer.replace(
            targetFile = targetJar,
            patchedFile = patchedJar,
            modifiedEntries = listOf("BOOT-INF/lib/biz.jar!/com/example/Foo.class"),
            note = "Hotfix #1",
            beforeMoveHook = { hookCalled = true }
        )

        assertTrue(hookCalled)
        assertTrue(result is ReplaceResult.Success)
        val success = result as ReplaceResult.Success
        assertNotNull(success.backupRecord)
        assertArrayEquals(newBytes, Files.readAllBytes(targetJar))
        assertEquals(ArchiveUtils.sha256(newBytes), success.newSha256)

        val history = backupManager.listBackups(targetJar)
        assertEquals(1, history.size)
        assertEquals("Hotfix #1", history[0].note)

        // Now rollback and confirm original bytes are restored bit-for-bit
        val rollback = replacer.rollback(history[0].id)
        assertTrue(rollback is RollbackResult.Success)
        assertArrayEquals(origBytes, Files.readAllBytes(targetJar))
    }

    @Test
    fun `windows file lock leaves original file intact and returns Locked`(@TempDir tempDir: Path) {
        if (!System.getProperty("os.name", "").lowercase().contains("win")) return

        val backupManager = BackupManager(tempDir.resolve("backups"))
        val replacer = SafeJarReplacer(backupManager)

        val targetJar = tempDir.resolve("locked.jar")
        val patchedJar = tempDir.resolve("locked.patched.jar")
        val origBytes = "LOCKED_ORIGINAL".toByteArray()
        val newBytes = "NEW_PATCHED".toByteArray()
        Files.write(targetJar, origBytes)
        Files.write(patchedJar, newBytes)

        // Scenario A: Open read handle (simulating a running JVM reading a JAR on Windows)
        Files.newInputStream(targetJar).use {
            val result = replacer.replace(
                targetFile = targetJar,
                patchedFile = patchedJar,
                modifiedEntries = listOf("com/example/A.class")
            )
            assertTrue(result is ReplaceResult.Locked, "Expected Locked with open read handle, got: $result")
        }
        assertArrayEquals(origBytes, Files.readAllBytes(targetJar))

        // Scenario B: Exclusive byte-range lock on Windows
        RandomAccessFile(targetJar.toFile(), "rw").use { raf ->
            raf.channel.lock().use {
                val result = replacer.replace(
                    targetFile = targetJar,
                    patchedFile = patchedJar,
                    modifiedEntries = listOf("com/example/A.class")
                )
                assertTrue(result is ReplaceResult.Locked, "Expected Locked with exclusive lock, got: $result")
            }
        }
        // Original file MUST remain completely untouched!
        assertArrayEquals(origBytes, Files.readAllBytes(targetJar))
    }
}

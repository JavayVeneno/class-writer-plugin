package com.classwriter.core.replace

import com.classwriter.core.archive.ArchiveUtils
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

sealed class ReplaceResult {
    data class Success(
        val targetFile: Path,
        val backupRecord: BackupRecord?,
        val newSha256: String
    ) : ReplaceResult()

    data class Locked(
        val targetFile: Path,
        val patchedFile: Path,
        val backupRecord: BackupRecord?,
        val reason: String
    ) : ReplaceResult()

    data class Failed(
        val targetFile: Path,
        val reason: String,
        val cause: Throwable? = null
    ) : ReplaceResult()
}

sealed class RollbackResult {
    data class Success(
        val restoredFile: Path,
        val backupRecord: BackupRecord
    ) : RollbackResult()

    data class Locked(
        val targetFile: Path,
        val backupRecord: BackupRecord,
        val reason: String
    ) : RollbackResult()

    data class Failed(
        val reason: String,
        val cause: Throwable? = null
    ) : RollbackResult()
}

/**
 * Performs Windows-safe atomic replacement of JAR/.class files:
 * 1. Creates and SHA-256 verifies a backup of the original file.
 * 2. Copies the new file into a temp file in the SAME directory as the target and checks SHA-256.
 * 3. Invokes [beforeMoveHook] so the IDE can release cached JarFileSystem/VFS handles.
 * 4. Attempts ATOMIC_MOVE (falling back to safe REPLACE_EXISTING move) and verifies final SHA-256.
 *    If Windows reports a file lock, leaves the original file untouched and reports [ReplaceResult.Locked].
 */
class SafeJarReplacer(private val backupManager: BackupManager) {

    fun replace(
        targetFile: Path,
        patchedFile: Path,
        modifiedEntries: List<String>,
        note: String = "",
        maxBackupsPerTarget: Int = 10,
        beforeMoveHook: () -> Unit = {}
    ): ReplaceResult {
        val target = targetFile.toAbsolutePath().normalize()
        val patched = patchedFile.toAbsolutePath().normalize()

        if (!Files.isRegularFile(patched)) {
            return ReplaceResult.Failed(target, "Patched file does not exist: $patched")
        }
        val targetParent = target.parent
            ?: return ReplaceResult.Failed(target, "Cannot resolve parent directory of $target")
        if (!Files.isDirectory(targetParent)) {
            return ReplaceResult.Failed(target, "Target directory does not exist: $targetParent")
        }

        val newSha256 = ArchiveUtils.sha256(patched)
        var backupRecord: BackupRecord? = null
        if (Files.isRegularFile(target)) {
            try {
                backupRecord = backupManager.createBackup(
                    originalFile = target,
                    patchedSourceFile = patched,
                    newSha256 = newSha256,
                    modifiedEntries = modifiedEntries,
                    note = note
                )
            } catch (ex: Exception) {
                if (isLikelyFileLockException(ex)) {
                    return ReplaceResult.Locked(
                        targetFile = target,
                        patchedFile = patched,
                        backupRecord = null,
                        reason = "Target file is exclusively locked by another process: ${ex.message}"
                    )
                }
                return ReplaceResult.Failed(target, "Failed to create backup before replacing: ${ex.message}", ex)
            }
        }

        val stagedTmp = Files.createTempFile(targetParent, ".${target.fileName}.classwriter-", ".tmp")
        try {
            Files.copy(patched, stagedTmp, StandardCopyOption.REPLACE_EXISTING)
            val stagedSha = ArchiveUtils.sha256(stagedTmp)
            if (stagedSha != newSha256) {
                return ReplaceResult.Failed(
                    target,
                    "Staged file SHA-256 mismatch before move (expected $newSha256, got $stagedSha)"
                )
            }

            beforeMoveHook()

            try {
                moveIntoPlace(stagedTmp, target)
            } catch (ex: AccessDeniedException) {
                return ReplaceResult.Locked(
                    targetFile = target,
                    patchedFile = patched,
                    backupRecord = backupRecord,
                    reason = "Target file is locked or access denied (e.g., held by a running JVM or IDE process): ${ex.message}"
                )
            } catch (ex: FileSystemException) {
                return ReplaceResult.Locked(
                    targetFile = target,
                    patchedFile = patched,
                    backupRecord = backupRecord,
                    reason = "Target file could not be replaced because it is in use: ${ex.message}"
                )
            }

            val finalSha = ArchiveUtils.sha256(target)
            if (finalSha != newSha256) {
                return ReplaceResult.Failed(
                    target,
                    "Post-replace SHA-256 verification failed (expected $newSha256, got $finalSha)"
                )
            }
            if (maxBackupsPerTarget > 0) {
                backupManager.pruneOldBackups(maxBackupsPerTarget)
            }
            return ReplaceResult.Success(target, backupRecord, newSha256)
        } catch (ex: Exception) {
            return ReplaceResult.Failed(target, "Unexpected error replacing file: ${ex.message}", ex)
        } finally {
            try {
                Files.deleteIfExists(stagedTmp)
            } catch (_: Exception) {
            }
        }
    }

    fun rollback(
        backupId: String,
        beforeMoveHook: () -> Unit = {}
    ): RollbackResult {
        val record = backupManager.findBackup(backupId)
            ?: return RollbackResult.Failed("Backup record not found: $backupId")
        val backupFile = Paths.get(record.backupPath)
        val target = Paths.get(record.originalPath).toAbsolutePath().normalize()

        if (!Files.isRegularFile(backupFile)) {
            return RollbackResult.Failed("Backup file missing on disk: $backupFile")
        }
        val backupSha = ArchiveUtils.sha256(backupFile)
        if (backupSha != record.originalSha256) {
            return RollbackResult.Failed(
                "Backup file integrity check failed (expected ${record.originalSha256}, got $backupSha)"
            )
        }
        val targetParent = target.parent
            ?: return RollbackResult.Failed("Cannot resolve parent directory of $target")
        Files.createDirectories(targetParent)

        val stagedTmp = Files.createTempFile(targetParent, ".${target.fileName}.rollback-", ".tmp")
        try {
            Files.copy(backupFile, stagedTmp, StandardCopyOption.REPLACE_EXISTING)
            beforeMoveHook()
            try {
                moveIntoPlace(stagedTmp, target)
            } catch (ex: AccessDeniedException) {
                return RollbackResult.Locked(
                    targetFile = target,
                    backupRecord = record,
                    reason = "Target file is locked or access denied during rollback: ${ex.message}"
                )
            } catch (ex: FileSystemException) {
                return RollbackResult.Locked(
                    targetFile = target,
                    backupRecord = record,
                    reason = "Target file is in use during rollback: ${ex.message}"
                )
            }

            val restoredSha = ArchiveUtils.sha256(target)
            if (restoredSha != record.originalSha256) {
                return RollbackResult.Failed(
                    "Post-rollback SHA-256 mismatch (expected ${record.originalSha256}, got $restoredSha)"
                )
            }
            return RollbackResult.Success(target, record)
        } catch (ex: Exception) {
            return RollbackResult.Failed("Unexpected rollback error: ${ex.message}", ex)
        } finally {
            try {
                Files.deleteIfExists(stagedTmp)
            } catch (_: Exception) {
            }
        }
    }

    private fun moveIntoPlace(sourceTmp: Path, target: Path) {
        try {
            Files.move(
                sourceTmp,
                target,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(sourceTmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun isLikelyFileLockException(ex: Throwable): Boolean {
        if (ex is AccessDeniedException || ex is FileSystemException) return true
        val msg = ex.message?.lowercase() ?: return false
        return msg.contains("lock") ||
            msg.contains("used by another process") ||
            msg.contains("access is denied") ||
            msg.contains("锁定") ||
            msg.contains("另一个程序正在使用") ||
            msg.contains("拒绝访问")
    }
}

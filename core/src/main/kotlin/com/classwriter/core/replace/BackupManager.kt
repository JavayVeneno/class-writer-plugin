package com.classwriter.core.replace

import com.classwriter.core.archive.ArchiveUtils
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

data class BackupRecord(
    val id: String,
    val originalPath: String,
    val backupPath: String,
    val patchedSourcePath: String,
    val originalSha256: String,
    val newSha256: String,
    val timestampEpochMs: Long,
    val modifiedEntries: List<String>,
    val note: String = ""
)

/**
 * Manages verified backups of replaced JAR / .class files and persists metadata to backups.json.
 */
class BackupManager(private val backupRootDir: Path) {

    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val indexFile: Path get() = backupRootDir.resolve("backups.json")

    @Synchronized
    fun createBackup(
        originalFile: Path,
        patchedSourceFile: Path,
        newSha256: String,
        modifiedEntries: List<String>,
        note: String = ""
    ): BackupRecord {
        require(Files.isRegularFile(originalFile)) { "Original file does not exist: $originalFile" }
        Files.createDirectories(backupRootDir)

        val origNormalized = originalFile.toAbsolutePath().normalize()
        val originalSha256 = ArchiveUtils.sha256(origNormalized)
        val now = System.currentTimeMillis()
        val stamp = TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(now))
        val id = "${stamp}-${UUID.randomUUID().toString().substring(0, 8)}"
        val safeName = origNormalized.fileName.toString().replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val backupFile = backupRootDir.resolve("${id}_${safeName}.bak")

        Files.copy(origNormalized, backupFile, StandardCopyOption.REPLACE_EXISTING)
        val backupSha256 = ArchiveUtils.sha256(backupFile)
        if (backupSha256 != originalSha256) {
            Files.deleteIfExists(backupFile)
            throw IllegalStateException(
                "Backup integrity check failed: expected SHA-256 $originalSha256, got $backupSha256"
            )
        }

        val record = BackupRecord(
            id = id,
            originalPath = origNormalized.toString(),
            backupPath = backupFile.toAbsolutePath().normalize().toString(),
            patchedSourcePath = patchedSourceFile.toAbsolutePath().normalize().toString(),
            originalSha256 = originalSha256,
            newSha256 = newSha256,
            timestampEpochMs = now,
            modifiedEntries = modifiedEntries.toList(),
            note = note
        )

        val records = loadRecordsMutable()
        records.add(0, record)
        saveRecords(records)
        return record
    }

    @Synchronized
    fun listBackups(originalFile: Path? = null): List<BackupRecord> {
        val all = loadRecordsMutable()
        if (originalFile == null) return all
        val normalized = originalFile.toAbsolutePath().normalize().toString()
        return all.filter { Paths.get(it.originalPath).toAbsolutePath().normalize().toString().equals(normalized, ignoreCase = isWindows()) }
    }

    @Synchronized
    fun findBackup(id: String): BackupRecord? = loadRecordsMutable().firstOrNull { it.id == id }

    @Synchronized
    fun deleteBackup(id: String): Boolean {
        val records = loadRecordsMutable()
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val removed = records.removeAt(idx)
        try {
            Files.deleteIfExists(Paths.get(removed.backupPath))
        } catch (_: Exception) {
        }
        saveRecords(records)
        return true
    }

    @Synchronized
    fun pruneOldBackups(maxPerTarget: Int) {
        if (maxPerTarget <= 0) return
        val records = loadRecordsMutable()
        val counts = HashMap<String, Int>()
        val kept = mutableListOf<BackupRecord>()
        for (rec in records) {
            val key = if (isWindows()) rec.originalPath.lowercase() else rec.originalPath
            val count = counts.getOrDefault(key, 0)
            if (count < maxPerTarget) {
                kept.add(rec)
                counts[key] = count + 1
            } else {
                try {
                    Files.deleteIfExists(Paths.get(rec.backupPath))
                } catch (_: Exception) {
                }
            }
        }
        saveRecords(kept)
    }

    private fun loadRecordsMutable(): MutableList<BackupRecord> {
        if (!Files.isRegularFile(indexFile)) return mutableListOf()
        return try {
            val json = Files.readString(indexFile, StandardCharsets.UTF_8)
            val type = object : TypeToken<MutableList<BackupRecord>>() {}.type
            gson.fromJson<MutableList<BackupRecord>>(json, type) ?: mutableListOf()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun saveRecords(records: List<BackupRecord>) {
        Files.createDirectories(backupRootDir)
        val tmp = backupRootDir.resolve("backups.json.tmp")
        Files.writeString(tmp, gson.toJson(records), StandardCharsets.UTF_8)
        Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name", "").lowercase().contains("win")

    companion object {
        private val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter
            .ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneId.systemDefault())
    }
}

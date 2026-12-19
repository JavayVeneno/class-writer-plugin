package com.classwriter.core.archive

import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.Attributes
import java.util.jar.Manifest

object ArchiveUtils {

    private val SIGNATURE_FILE_REGEX = Regex(
        "^META-INF/[^/]+\\.(SF|RSA|DSA|EC)$",
        RegexOption.IGNORE_CASE
    )
    private val SIG_PREFIX_REGEX = Regex("^META-INF/SIG-[^/]+$", RegexOption.IGNORE_CASE)

    fun isSignatureFile(entryName: String): Boolean {
        val normalized = entryName.replace('\\', '/').removePrefix("/")
        return SIGNATURE_FILE_REGEX.matches(normalized) || SIG_PREFIX_REGEX.matches(normalized)
    }

    fun isNestedArchiveEntry(entryName: String): Boolean {
        val lower = entryName.lowercase()
        return !lower.endsWith("/") && (lower.endsWith(".jar") || lower.endsWith(".war") || lower.endsWith(".zip"))
    }

    fun shouldDefaultToStored(entryPath: String): Boolean {
        val normalized = entryPath.replace('\\', '/').removePrefix("/")
        return (normalized.startsWith("BOOT-INF/lib/") || normalized.startsWith("WEB-INF/lib/")) &&
            normalized.endsWith(".jar", ignoreCase = true)
    }

    fun detectSignatureFiles(zipFile: ZipFile): List<String> {
        val result = mutableListOf<String>()
        val entries = zipFile.entries
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            if (isSignatureFile(name)) {
                result.add(name)
            }
        }
        return result.sorted()
    }

    /**
     * Detects the length in bytes of any executable preamble (e.g., Spring Boot bash launch script)
     * prepended before the first ZIP Local File Header (PK\x03\x04).
     */
    fun detectPreambleLength(archiveFile: Path): Long {
        if (!Files.isRegularFile(archiveFile)) return 0L
        val fileSize = Files.size(archiveFile)
        if (fileSize < 4) return 0L

        // Fast check: standard ZIP starts with PK\x03\x04 (local header) or PK\x05\x06 (empty zip EOCD).
        RandomAccessFile(archiveFile.toFile(), "r").use { raf ->
            val b0 = raf.read()
            val b1 = raf.read()
            val b2 = raf.read()
            val b3 = raf.read()
            if (b0 == 0x50 && b1 == 0x4B && ((b2 == 0x03 && b3 == 0x04) || (b2 == 0x05 && b3 == 0x06))) {
                return 0L
            }
        }

        // Open with Commons Compress ZipFile and inspect the earliest localHeaderOffset.
        ZipFile(archiveFile.toFile()).use { zip ->
            var minOffset = Long.MAX_VALUE
            val entries = zip.entriesInPhysicalOrder
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val offset = entry.localHeaderOffset
                if (offset >= 0 && offset < minOffset) {
                    minOffset = offset
                }
            }
            if (minOffset != Long.MAX_VALUE && minOffset > 0) {
                return minOffset
            }
        }
        return 0L
    }

    /**
     * Strips digest attributes from META-INF/MANIFEST.MF while preserving all main attributes
     * (Main-Class, Start-Class, Spring-Boot-*, Multi-Release, etc.) and non-digest entry attributes.
     */
    fun stripManifestDigests(manifestBytes: ByteArray): ByteArray {
        val manifest = Manifest(ByteArrayInputStream(manifestBytes))
        val cleaned = Manifest()
        cleaned.mainAttributes.putAll(manifest.mainAttributes)
        if (!cleaned.mainAttributes.containsKey(Attributes.Name.MANIFEST_VERSION)) {
            cleaned.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        }
        for ((entryName, attrs) in manifest.entries) {
            val keptAttrs = Attributes()
            for ((k, v) in attrs) {
                val keyName = k.toString()
                if (!isDigestAttribute(keyName)) {
                    keptAttrs[k] = v
                }
            }
            if (keptAttrs.isNotEmpty()) {
                cleaned.entries[entryName] = keptAttrs
            }
        }
        val out = ByteArrayOutputStream()
        cleaned.write(out)
        return out.toByteArray()
    }

    private fun isDigestAttribute(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith("-digest") ||
            lower.endsWith("-digest-manifest") ||
            lower == "digest-algorithms" ||
            lower == "magic"
    }

    fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

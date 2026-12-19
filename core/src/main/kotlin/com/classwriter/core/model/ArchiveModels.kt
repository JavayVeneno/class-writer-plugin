package com.classwriter.core.model

import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.Deflater

/**
 * Unified location of a target entry inside a standalone .class file, a JAR/WAR/ZIP,
 * or an arbitrarily deeply nested archive (e.g. Spring Boot fat JAR -> BOOT-INF/lib/biz.jar -> class).
 */
data class ArchiveTarget(
    val outerFile: Path,
    val nestedChain: List<String> = emptyList(),
    val entryPath: String = ""
) {
    val normalizedNestedChain: List<String> = nestedChain.map(::normalizeZipPath)
    val normalizedEntryPath: String = normalizeZipPath(entryPath)

    val isStandaloneClass: Boolean
        get() = normalizedNestedChain.isEmpty() &&
            normalizedEntryPath.isEmpty() &&
            outerFile.fileName.toString().endsWith(".class", ignoreCase = true)

    val isNested: Boolean
        get() = normalizedNestedChain.isNotEmpty()

    fun displayPath(): String {
        val parts = mutableListOf(outerFile.fileName.toString())
        parts.addAll(normalizedNestedChain)
        if (normalizedEntryPath.isNotEmpty()) {
            parts.add(normalizedEntryPath)
        }
        return parts.joinToString("!/")
    }

    fun fullDisplayPath(): String {
        val parts = mutableListOf(outerFile.toAbsolutePath().normalize().toString())
        parts.addAll(normalizedNestedChain)
        if (normalizedEntryPath.isNotEmpty()) {
            parts.add(normalizedEntryPath)
        }
        return parts.joinToString("!/")
    }

    companion object {
        fun normalizeZipPath(path: String): String {
            val normalized = path.replace('\\', '/').trim().removePrefix("/")
            require(!normalized.split('/').any { it == ".." }) {
                "Invalid archive entry path containing '..': $path"
            }
            return normalized
        }

        /**
         * Parses paths like:
         * - jar:///E:/app/demo.jar!/com/foo/Bar.class
         * - E:/app/demo.jar!/BOOT-INF/lib/biz.jar!/com/foo/Bar.class
         * - E:/classes/com/foo/Bar.class
         */
        fun parse(rawPath: String): ArchiveTarget? {
            if (rawPath.isBlank()) return null
            var cleaned = rawPath.trim()
            if (cleaned.startsWith("jar://", ignoreCase = true)) {
                cleaned = cleaned.removePrefix("jar://")
            } else if (cleaned.startsWith("file://", ignoreCase = true)) {
                cleaned = cleaned.removePrefix("file://")
            }
            // On Windows, URI-style paths sometimes start with "/C:/..."
            if (cleaned.length >= 3 && cleaned[0] == '/' && cleaned[2] == ':') {
                cleaned = cleaned.substring(1)
            }
            val segments = cleaned.split("!/").filter { it.isNotEmpty() }
            if (segments.isEmpty()) return null
            val outer = Paths.get(segments.first()).toAbsolutePath().normalize()
            return when (segments.size) {
                1 -> ArchiveTarget(outerFile = outer)
                2 -> ArchiveTarget(
                    outerFile = outer,
                    nestedChain = emptyList(),
                    entryPath = normalizeZipPath(segments[1])
                )
                else -> ArchiveTarget(
                    outerFile = outer,
                    nestedChain = segments.subList(1, segments.size - 1).map(::normalizeZipPath),
                    entryPath = normalizeZipPath(segments.last())
                )
            }
        }
    }
}

enum class PatchOperationType {
    PUT,
    DELETE
}

data class ArchivePatchEntry(
    val nestedChain: List<String>,
    val entryPath: String,
    val operation: PatchOperationType,
    val bytes: ByteArray? = null,
    val sourceDescription: String = ""
) {
    val normalizedNestedChain: List<String> = nestedChain.map(ArchiveTarget::normalizeZipPath)
    val normalizedEntryPath: String = ArchiveTarget.normalizeZipPath(entryPath)

    init {
        if (operation == PatchOperationType.PUT) {
            require(bytes != null) { "PUT patch entry requires non-null bytes: $entryPath" }
        }
    }

    fun targetKey(): String = (normalizedNestedChain + normalizedEntryPath).joinToString("!/")

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArchivePatchEntry) return false
        return normalizedNestedChain == other.normalizedNestedChain &&
            normalizedEntryPath == other.normalizedEntryPath &&
            operation == other.operation &&
            (bytes?.contentEquals(other.bytes ?: return false) ?: (other.bytes == null)) &&
            sourceDescription == other.sourceDescription
    }

    override fun hashCode(): Int {
        var result = normalizedNestedChain.hashCode()
        result = 31 * result + normalizedEntryPath.hashCode()
        result = 31 * result + operation.hashCode()
        result = 31 * result + (bytes?.contentHashCode() ?: 0)
        result = 31 * result + sourceDescription.hashCode()
        return result
    }
}

/**
 * In-memory staging queue holding multiple class/resource edits against a single outer archive
 * so all changes can be applied in one lossless rebuild pass.
 */
class PatchSession(val outerFile: Path) {
    private val entries = LinkedHashMap<String, ArchivePatchEntry>()

    fun put(
        nestedChain: List<String>,
        entryPath: String,
        bytes: ByteArray,
        sourceDescription: String = ""
    ) {
        val patch = ArchivePatchEntry(
            nestedChain = nestedChain,
            entryPath = entryPath,
            operation = PatchOperationType.PUT,
            bytes = bytes.copyOf(),
            sourceDescription = sourceDescription
        )
        entries[patch.targetKey()] = patch
    }

    fun put(target: ArchiveTarget, bytes: ByteArray, sourceDescription: String = "") {
        require(target.outerFile.toAbsolutePath().normalize() == outerFile.toAbsolutePath().normalize()) {
            "Target outer file ${target.outerFile} does not match session outer file $outerFile"
        }
        put(target.normalizedNestedChain, target.normalizedEntryPath, bytes, sourceDescription)
    }

    fun delete(nestedChain: List<String>, entryPath: String, sourceDescription: String = "") {
        val patch = ArchivePatchEntry(
            nestedChain = nestedChain,
            entryPath = entryPath,
            operation = PatchOperationType.DELETE,
            bytes = null,
            sourceDescription = sourceDescription
        )
        entries[patch.targetKey()] = patch
    }

    fun removePatch(targetKey: String): ArchivePatchEntry? = entries.remove(targetKey)

    fun listPatches(): List<ArchivePatchEntry> = entries.values.toList()

    fun isEmpty(): Boolean = entries.isEmpty()

    fun size(): Int = entries.size

    fun clear() = entries.clear()
}

enum class SignaturePolicy {
    /** Fail with SignedArchiveException so the caller/UI can ask the user explicitly. */
    PROMPT_OR_FAIL,
    /** Strip META-INF signature files and manifest digests on modified archive layers only. */
    STRIP_SIGNATURES,
    /** Leave signature files untouched (warning: JVM may throw SecurityException at runtime). */
    KEEP_AS_IS
}

data class RebuildOptions(
    val signaturePolicy: SignaturePolicy = SignaturePolicy.STRIP_SIGNATURES,
    val preservePreamble: Boolean = true,
    val compressionLevelForNewEntries: Int = Deflater.DEFAULT_COMPRESSION
)

data class RebuildResult(
    val outputFile: Path,
    val modifiedLayers: List<String>,
    val strippedSignatureLayers: List<String>,
    val warnings: List<String>,
    val appliedPatches: Int
)

class SignedArchiveException(
    val layerDisplayName: String,
    val signatureFiles: List<String>
) : RuntimeException(
    "Archive layer '$layerDisplayName' is digitally signed (${signatureFiles.joinToString(", ")}). " +
        "Modifying it without stripping or re-signing will cause SecurityException at runtime."
)

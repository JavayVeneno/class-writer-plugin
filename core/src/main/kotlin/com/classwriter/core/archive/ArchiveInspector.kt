package com.classwriter.core.archive

import com.classwriter.core.model.ArchiveTarget
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry

data class ArchiveEntrySummary(
    val name: String,
    val isDirectory: Boolean,
    val isNestedArchive: Boolean,
    val size: Long,
    val compressedSize: Long,
    val method: Int,
    val crc: Long
) {
    val isStored: Boolean get() = method == ZipEntry.STORED
}

data class ArchiveLayerInfo(
    val layerDisplayName: String,
    val entryCount: Int,
    val signatureFiles: List<String>,
    val preambleLength: Long,
    val mainClass: String?,
    val startClass: String?,
    val multiRelease: Boolean
)

/**
 * Read-only inspector for single and arbitrarily nested JAR/WAR/ZIP archives.
 */
object ArchiveInspector {

    fun listEntries(outerFile: Path, nestedChain: List<String> = emptyList()): List<ArchiveEntrySummary> {
        return withArchiveLayer(outerFile, nestedChain) { zipFile ->
            val result = mutableListOf<ArchiveEntrySummary>()
            val entries = zipFile.entriesInPhysicalOrder
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                result.add(
                    ArchiveEntrySummary(
                        name = e.name,
                        isDirectory = e.isDirectory,
                        isNestedArchive = !e.isDirectory && ArchiveUtils.isNestedArchiveEntry(e.name),
                        size = e.size,
                        compressedSize = e.compressedSize,
                        method = e.method,
                        crc = e.crc
                    )
                )
            }
            result
        }
    }

    fun inspectLayer(outerFile: Path, nestedChain: List<String> = emptyList()): ArchiveLayerInfo {
        val preambleLen = if (nestedChain.isEmpty()) ArchiveUtils.detectPreambleLength(outerFile) else 0L
        return withArchiveLayer(outerFile, nestedChain) { zipFile ->
            var count = 0
            val entries = zipFile.entries
            while (entries.hasMoreElements()) {
                entries.nextElement()
                count++
            }
            val sigs = ArchiveUtils.detectSignatureFiles(zipFile)
            var mainClass: String? = null
            var startClass: String? = null
            var multiRelease = false
            val manifestEntry = zipFile.getEntry("META-INF/MANIFEST.MF")
            if (manifestEntry != null) {
                zipFile.getInputStream(manifestEntry).use { input ->
                    val manifest = java.util.jar.Manifest(input)
                    mainClass = manifest.mainAttributes.getValue("Main-Class")
                    startClass = manifest.mainAttributes.getValue("Start-Class")
                    multiRelease = manifest.mainAttributes.getValue("Multi-Release")
                        ?.equals("true", ignoreCase = true) == true
                }
            }
            val layerName = if (nestedChain.isEmpty()) {
                outerFile.fileName.toString()
            } else {
                (listOf(outerFile.fileName.toString()) + nestedChain).joinToString("!/")
            }
            ArchiveLayerInfo(
                layerDisplayName = layerName,
                entryCount = count,
                signatureFiles = sigs,
                preambleLength = preambleLen,
                mainClass = mainClass,
                startClass = startClass,
                multiRelease = multiRelease
            )
        }
    }

    fun readEntryBytes(target: ArchiveTarget): ByteArray? {
        if (target.isStandaloneClass) {
            return if (Files.isRegularFile(target.outerFile)) Files.readAllBytes(target.outerFile) else null
        }
        return withArchiveLayer(target.outerFile, target.normalizedNestedChain) { zipFile ->
            val entry = zipFile.getEntry(target.normalizedEntryPath) ?: return@withArchiveLayer null
            readAllBytes(zipFile, entry)
        }
    }

    /**
     * Lists all entry names inside the same archive layer as [target] matching a predicate.
     */
    fun listSiblingEntryNames(
        outerFile: Path,
        nestedChain: List<String>,
        predicate: (String) -> Boolean
    ): List<String> {
        return withArchiveLayer(outerFile, nestedChain) { zipFile ->
            val result = mutableListOf<String>()
            val entries = zipFile.entriesInPhysicalOrder
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (predicate(name)) result.add(name)
            }
            result
        }
    }

    /**
     * Recursively searches [outerFile] (including nested JARs under BOOT-INF/lib or WEB-INF/lib)
     * for all occurrences of a class identified by its JVM internal name (e.g. "com/example/Foo").
     */
    fun findClassLocations(
        outerFile: Path,
        internalName: String,
        maxDepth: Int = 3
    ): List<ArchiveTarget> {
        val normalizedInternal = ArchiveTarget.normalizeZipPath(internalName).removeSuffix(".class")
        val targetSuffix = "$normalizedInternal.class"
        if (outerFile.fileName.toString().endsWith(".class", ignoreCase = true)) {
            return listOf(ArchiveTarget(outerFile))
        }
        val matches = mutableListOf<ArchiveTarget>()
        val tempDir = Files.createTempDirectory("class-writer-search-")
        try {
            searchArchiveRecursive(
                outerFile = outerFile,
                currentZipPath = outerFile,
                nestedChain = emptyList(),
                targetSuffix = targetSuffix,
                maxDepth = maxDepth,
                tempDir = tempDir,
                matches = matches
            )
        } finally {
            deleteRecursivelyQuietly(tempDir)
        }
        return matches
    }

    private fun searchArchiveRecursive(
        outerFile: Path,
        currentZipPath: Path,
        nestedChain: List<String>,
        targetSuffix: String,
        maxDepth: Int,
        tempDir: Path,
        matches: MutableList<ArchiveTarget>
    ) {
        ZipFile(currentZipPath.toFile()).use { zip ->
            val nestedArchives = mutableListOf<ZipArchiveEntry>()
            val entries = zip.entriesInPhysicalOrder
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (matchesClassEntryPath(name, targetSuffix)) {
                    matches.add(
                        ArchiveTarget(
                            outerFile = outerFile,
                            nestedChain = nestedChain,
                            entryPath = name
                        )
                    )
                } else if (nestedChain.size < maxDepth && ArchiveUtils.isNestedArchiveEntry(name)) {
                    nestedArchives.add(entry)
                }
            }
            for (nestedEntry in nestedArchives) {
                val extracted = Files.createTempFile(tempDir, "nested-", ".jar")
                try {
                    zip.getInputStream(nestedEntry).use { input ->
                        Files.newOutputStream(extracted).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                    searchArchiveRecursive(
                        outerFile = outerFile,
                        currentZipPath = extracted,
                        nestedChain = nestedChain + nestedEntry.name,
                        targetSuffix = targetSuffix,
                        maxDepth = maxDepth,
                        tempDir = tempDir,
                        matches = matches
                    )
                } catch (_: Exception) {
                    // Ignore non-ZIP or corrupt nested blobs during search
                } finally {
                    Files.deleteIfExists(extracted)
                }
            }
        }
    }

    internal fun matchesClassEntryPath(entryName: String, classRelPath: String): Boolean {
        if (entryName == classRelPath) return true
        if (entryName == "BOOT-INF/classes/$classRelPath") return true
        if (entryName == "WEB-INF/classes/$classRelPath") return true
        if (entryName.startsWith("META-INF/versions/")) {
            val rest = entryName.removePrefix("META-INF/versions/")
            val slashIdx = rest.indexOf('/')
            if (slashIdx > 0 && rest.substring(slashIdx + 1) == classRelPath) {
                return true
            }
        }
        return false
    }

    /**
     * Opens the archive at [nestedChain] inside [outerFile], extracting intermediate layers
     * to temporary files and cleaning them up immediately after [block] finishes.
     */
    fun <T> withArchiveLayer(
        outerFile: Path,
        nestedChain: List<String>,
        block: (ZipFile) -> T
    ): T {
        if (nestedChain.isEmpty()) {
            return ZipFile(outerFile.toFile()).use(block)
        }
        val tempDir = Files.createTempDirectory("class-writer-inspect-")
        try {
            var currentFile = outerFile
            for ((idx, nestedPath) in nestedChain.withIndex()) {
                val normalized = ArchiveTarget.normalizeZipPath(nestedPath)
                val nextFile = tempDir.resolve("layer-$idx.jar")
                ZipFile(currentFile.toFile()).use { zip ->
                    val entry = zip.getEntry(normalized)
                        ?: throw IllegalArgumentException(
                            "Nested archive '$normalized' not found in ${currentFile.fileName}"
                        )
                    zip.getInputStream(entry).use { input ->
                        Files.newOutputStream(nextFile).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                }
                currentFile = nextFile
            }
            return ZipFile(currentFile.toFile()).use(block)
        } finally {
            deleteRecursivelyQuietly(tempDir)
        }
    }

    internal fun readAllBytes(zipFile: ZipFile, entry: ZipArchiveEntry): ByteArray {
        val out = ByteArrayOutputStream(entry.size.coerceIn(256L, 16 * 1024 * 1024L).toInt())
        zipFile.getInputStream(entry).use { it.copyTo(out) }
        return out.toByteArray()
    }

    internal fun deleteRecursivelyQuietly(path: Path) {
        if (!Files.exists(path)) return
        try {
            Files.walk(path)
                .sorted(Comparator.reverseOrder())
                .forEach { Files.deleteIfExists(it) }
        } catch (_: Exception) {
            // Best-effort cleanup
        }
    }
}

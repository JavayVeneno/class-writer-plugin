package com.classwriter.core.archive

import com.classwriter.core.model.ArchivePatchEntry
import com.classwriter.core.model.ArchiveTarget
import com.classwriter.core.model.PatchOperationType
import com.classwriter.core.model.PatchSession
import com.classwriter.core.model.RebuildOptions
import com.classwriter.core.model.RebuildResult
import com.classwriter.core.model.SignaturePolicy
import com.classwriter.core.model.SignedArchiveException
import org.apache.commons.compress.archivers.zip.GeneralPurposeBit
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipShort
import java.io.BufferedOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.ZipEntry

/**
 * Lossless bottom-up archive rebuilder supporting single JARs, WARs, Spring Boot fat JARs
 * (STORED nested JARs + executable shell launch script preambles), Multi-Release JARs,
 * signed archives, and mixed encrypted/unencrypted class JARs via raw byte-stream copying.
 */
class NestedJarRebuilder {

    fun rebuild(
        session: PatchSession,
        outputFile: Path,
        options: RebuildOptions = RebuildOptions()
    ): RebuildResult = rebuild(session.outerFile, session.listPatches(), outputFile, options)

    fun rebuild(
        outerFile: Path,
        patches: List<ArchivePatchEntry>,
        outputFile: Path,
        options: RebuildOptions = RebuildOptions()
    ): RebuildResult {
        require(Files.isRegularFile(outerFile)) { "Source file does not exist: $outerFile" }
        require(patches.isNotEmpty()) { "Patch list must not be empty" }

        val outputParent = outputFile.toAbsolutePath().normalize().parent
        if (outputParent != null) {
            Files.createDirectories(outputParent)
        }

        // Standalone .class file fast path
        if (outerFile.fileName.toString().endsWith(".class", ignoreCase = true) &&
            patches.all { it.normalizedNestedChain.isEmpty() && it.normalizedEntryPath.isEmpty() }
        ) {
            val latestPut = patches.lastOrNull { it.operation == PatchOperationType.PUT }
                ?: throw IllegalArgumentException("Cannot DELETE a standalone .class file without replacement bytes")
            val bytes = latestPut.bytes!!
            val stagedOut = Files.createTempFile(outputParent, ".classwriter-out-", ".tmp")
            try {
                Files.write(stagedOut, bytes)
                Files.move(stagedOut, outputFile, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(stagedOut)
            }
            return RebuildResult(
                outputFile = outputFile,
                modifiedLayers = listOf(outerFile.fileName.toString()),
                strippedSignatureLayers = emptyList(),
                warnings = emptyList(),
                appliedPatches = 1
            )
        }

        val workDir = Files.createTempDirectory("class-writer-rebuild-")
        val modifiedLayers = mutableListOf<String>()
        val strippedSignatureLayers = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        try {
            val builtFile = workDir.resolve("rebuilt-outer.jar")
            rebuildLayer(
                sourceArchive = outerFile,
                layerDisplayName = outerFile.fileName.toString(),
                isOutermost = true,
                patches = patches,
                targetFile = builtFile,
                workDir = workDir,
                options = options,
                modifiedLayers = modifiedLayers,
                strippedSignatureLayers = strippedSignatureLayers,
                warnings = warnings
            )
            // Stage in output parent directory before moving into place
            val stagedOut = Files.createTempFile(outputParent, ".classwriter-out-", ".tmp")
            try {
                Files.copy(builtFile, stagedOut, StandardCopyOption.REPLACE_EXISTING)
                Files.move(stagedOut, outputFile, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(stagedOut)
            }
            return RebuildResult(
                outputFile = outputFile,
                modifiedLayers = modifiedLayers,
                strippedSignatureLayers = strippedSignatureLayers,
                warnings = warnings,
                appliedPatches = patches.size
            )
        } finally {
            ArchiveInspector.deleteRecursivelyQuietly(workDir)
        }
    }

    private fun rebuildLayer(
        sourceArchive: Path,
        layerDisplayName: String,
        isOutermost: Boolean,
        patches: List<ArchivePatchEntry>,
        targetFile: Path,
        workDir: Path,
        options: RebuildOptions,
        modifiedLayers: MutableList<String>,
        strippedSignatureLayers: MutableList<String>,
        warnings: MutableList<String>
    ) {
        val directPatches = LinkedHashMap<String, ArchivePatchEntry>()
        val childPatchesByNestedName = LinkedHashMap<String, MutableList<ArchivePatchEntry>>()

        for (patch in patches) {
            if (patch.normalizedNestedChain.isEmpty()) {
                directPatches[patch.normalizedEntryPath] = patch
            } else {
                val nextNested = patch.normalizedNestedChain.first()
                val childPatch = patch.copy(nestedChain = patch.normalizedNestedChain.drop(1))
                childPatchesByNestedName.computeIfAbsent(nextNested) { mutableListOf() }.add(childPatch)
            }
        }

        val preambleLength = if (isOutermost && options.preservePreamble) {
            ArchiveUtils.detectPreambleLength(sourceArchive)
        } else {
            0L
        }

        ZipFile(sourceArchive.toFile()).use { zipFile ->
            val signatureFiles = ArchiveUtils.detectSignatureFiles(zipFile)
            var stripSignaturesHere = false
            if (signatureFiles.isNotEmpty()) {
                when (options.signaturePolicy) {
                    SignaturePolicy.PROMPT_OR_FAIL ->
                        throw SignedArchiveException(layerDisplayName, signatureFiles)
                    SignaturePolicy.STRIP_SIGNATURES -> {
                        stripSignaturesHere = true
                        strippedSignatureLayers.add(layerDisplayName)
                        warnings.add(
                            "Stripped digital signatures from '$layerDisplayName' (${signatureFiles.joinToString(", ")})"
                        )
                    }
                    SignaturePolicy.KEEP_AS_IS -> {
                        warnings.add(
                            "Kept original signatures on modified layer '$layerDisplayName'; JVM may fail digest verification."
                        )
                    }
                }
            }

            // Step 1: Recursively rebuild all modified child nested archives first (bottom-up)
            val rebuiltChildren = HashMap<String, RebuiltChildArchive>()
            for ((nestedName, childPatches) in childPatchesByNestedName) {
                val origChildEntry = zipFile.getEntry(nestedName)
                    ?: throw IllegalArgumentException(
                        "Nested archive entry '$nestedName' not found inside '$layerDisplayName'"
                    )
                val extractedChild = Files.createTempFile(workDir, "src-nested-", ".jar")
                zipFile.getInputStream(origChildEntry).use { input ->
                    Files.newOutputStream(extractedChild).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                val rebuiltChildPath = Files.createTempFile(workDir, "rebuilt-nested-", ".jar")
                rebuildLayer(
                    sourceArchive = extractedChild,
                    layerDisplayName = "$layerDisplayName!/$nestedName",
                    isOutermost = false,
                    patches = childPatches,
                    targetFile = rebuiltChildPath,
                    workDir = workDir,
                    options = options,
                    modifiedLayers = modifiedLayers,
                    strippedSignatureLayers = strippedSignatureLayers,
                    warnings = warnings
                )
                Files.deleteIfExists(extractedChild)
                val stats = computeSizeAndCrc(rebuiltChildPath)
                rebuiltChildren[nestedName] = RebuiltChildArchive(rebuiltChildPath, stats.size, stats.crc32)
            }

            // Step 2: Stream-write this archive preserving exact entry order and raw bytes of untouched entries
            val writtenNames = HashSet<String>()
            val existingDirNames = HashSet<String>()

            Files.newOutputStream(targetFile).use { rawFileOut ->
                val bufferedOut = BufferedOutputStream(rawFileOut, 128 * 1024)
                if (preambleLength > 0L) {
                    copyPreamble(sourceArchive, preambleLength, bufferedOut)
                    bufferedOut.flush()
                }
                ZipArchiveOutputStream(bufferedOut).use { zos ->
                    zos.setUseZip64(Zip64Mode.AsNeeded)
                    zos.setLevel(options.compressionLevelForNewEntries)

                    val entries = zipFile.entriesInPhysicalOrder
                    while (entries.hasMoreElements()) {
                        val origEntry = entries.nextElement()
                        val name = origEntry.name

                        if (origEntry.isDirectory) {
                            existingDirNames.add(name)
                        }

                        // Skip signature files if stripping signatures on this modified layer
                        if (stripSignaturesHere && ArchiveUtils.isSignatureFile(name)) {
                            continue
                        }

                        val rebuiltChild = rebuiltChildren[name]
                        val directPatch = directPatches[name]

                        when {
                            rebuiltChild != null -> {
                                writeReplacedFileEntry(
                                    zos = zos,
                                    template = origEntry,
                                    sourceFile = rebuiltChild.file,
                                    size = rebuiltChild.size,
                                    crc32 = rebuiltChild.crc32
                                )
                                writtenNames.add(name)
                            }
                            directPatch != null -> {
                                writtenNames.add(name)
                                when (directPatch.operation) {
                                    PatchOperationType.DELETE -> {
                                        // Intentionally omitted
                                    }
                                    PatchOperationType.PUT -> {
                                        writeReplacedBytesEntry(
                                            zos = zos,
                                            template = origEntry,
                                            bytes = directPatch.bytes!!
                                        )
                                    }
                                }
                            }
                            stripSignaturesHere && name.equals("META-INF/MANIFEST.MF", ignoreCase = true) -> {
                                val origManifestBytes = ArchiveInspector.readAllBytes(zipFile, origEntry)
                                val cleanedManifest = ArchiveUtils.stripManifestDigests(origManifestBytes)
                                writeReplacedBytesEntry(
                                    zos = zos,
                                    template = origEntry,
                                    bytes = cleanedManifest
                                )
                                writtenNames.add(name)
                            }
                            else -> {
                                // Untouched entry: raw byte-level copy (zero recompression, zero perturbation)
                                copyEntryRaw(zipFile, origEntry, zos)
                                writtenNames.add(name)
                            }
                        }
                    }

                    // Step 3: Append brand-new PUT entries that did not exist in the original archive
                    for ((entryPath, patch) in directPatches) {
                        if (patch.operation != PatchOperationType.PUT) continue
                        if (entryPath in writtenNames) continue
                        ensureParentDirectoryEntries(zos, entryPath, existingDirNames)
                        writeNewBytesEntry(zos, entryPath, patch.bytes!!)
                        writtenNames.add(entryPath)
                    }
                    zos.finish()
                }
            }
            modifiedLayers.add(layerDisplayName)
        }
    }

    private fun copyPreamble(sourceFile: Path, preambleLength: Long, out: BufferedOutputStream) {
        Files.newInputStream(sourceFile).use { input ->
            var remaining = preambleLength
            val buf = ByteArray(64 * 1024)
            while (remaining > 0) {
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val read = input.read(buf, 0, toRead)
                if (read <= 0) {
                    throw IllegalStateException("Unexpected EOF while copying executable JAR preamble")
                }
                out.write(buf, 0, read)
                remaining -= read
            }
        }
    }

    private fun copyEntryRaw(
        zipFile: ZipFile,
        origEntry: ZipArchiveEntry,
        zos: ZipArchiveOutputStream
    ) {
        val rawStream: InputStream = zipFile.getRawInputStream(origEntry)
            ?: throw IllegalStateException("Failed to open raw stream for archive entry: ${origEntry.name}")
        rawStream.use { input ->
            val cloned = cloneMetadata(origEntry)
            cloned.method = origEntry.method
            cloned.size = origEntry.size
            cloned.compressedSize = origEntry.compressedSize
            cloned.crc = origEntry.crc
            zos.addRawArchiveEntry(cloned, input)
        }
    }

    private fun writeReplacedFileEntry(
        zos: ZipArchiveOutputStream,
        template: ZipArchiveEntry,
        sourceFile: Path,
        size: Long,
        crc32: Long
    ) {
        val entry = cloneMetadata(template, stripZip64Extra = true)
        val method = if (template.method == ZipEntry.STORED || ArchiveUtils.shouldDefaultToStored(template.name)) {
            ZipEntry.STORED
        } else {
            ZipEntry.DEFLATED
        }
        entry.method = method
        if (method == ZipEntry.STORED) {
            entry.size = size
            entry.compressedSize = size
            entry.crc = crc32
        } else {
            entry.size = size
            entry.compressedSize = -1L
            entry.crc = 0L
        }
        zos.putArchiveEntry(entry)
        Files.newInputStream(sourceFile).use { it.copyTo(zos, bufferSize = 64 * 1024) }
        zos.closeArchiveEntry()
    }

    private fun writeReplacedBytesEntry(
        zos: ZipArchiveOutputStream,
        template: ZipArchiveEntry,
        bytes: ByteArray
    ) {
        val entry = cloneMetadata(template, stripZip64Extra = true)
        val method = if (template.method == ZipEntry.STORED || ArchiveUtils.shouldDefaultToStored(template.name)) {
            ZipEntry.STORED
        } else {
            ZipEntry.DEFLATED
        }
        entry.method = method
        if (method == ZipEntry.STORED) {
            entry.size = bytes.size.toLong()
            entry.compressedSize = bytes.size.toLong()
            entry.crc = computeCrc32(bytes)
        } else {
            entry.size = bytes.size.toLong()
            entry.compressedSize = -1L
            entry.crc = 0L
        }
        zos.putArchiveEntry(entry)
        zos.write(bytes)
        zos.closeArchiveEntry()
    }

    private fun writeNewBytesEntry(
        zos: ZipArchiveOutputStream,
        entryPath: String,
        bytes: ByteArray
    ) {
        val normalized = ArchiveTarget.normalizeZipPath(entryPath)
        val entry = ZipArchiveEntry(normalized)
        entry.time = System.currentTimeMillis()
        val stored = ArchiveUtils.shouldDefaultToStored(normalized)
        entry.method = if (stored) ZipEntry.STORED else ZipEntry.DEFLATED
        if (stored) {
            entry.size = bytes.size.toLong()
            entry.compressedSize = bytes.size.toLong()
            entry.crc = computeCrc32(bytes)
        } else {
            entry.size = bytes.size.toLong()
        }
        zos.putArchiveEntry(entry)
        zos.write(bytes)
        zos.closeArchiveEntry()
    }

    private fun ensureParentDirectoryEntries(
        zos: ZipArchiveOutputStream,
        entryPath: String,
        existingDirNames: MutableSet<String>
    ) {
        var idx = entryPath.indexOf('/')
        while (idx > 0) {
            val dirName = entryPath.substring(0, idx + 1)
            if (existingDirNames.add(dirName)) {
                val dirEntry = ZipArchiveEntry(dirName)
                dirEntry.method = ZipEntry.STORED
                dirEntry.size = 0L
                dirEntry.compressedSize = 0L
                dirEntry.crc = 0L
                dirEntry.time = System.currentTimeMillis()
                zos.putArchiveEntry(dirEntry)
                zos.closeArchiveEntry()
            }
            idx = entryPath.indexOf('/', idx + 1)
        }
    }

    private fun cloneMetadata(orig: ZipArchiveEntry, stripZip64Extra: Boolean = false): ZipArchiveEntry {
        // Copy constructor preserves platform, externalAttributes, internalAttributes, extra, comment, time, etc.
        val clone = ZipArchiveEntry(orig)
        if (stripZip64Extra) {
            try {
                clone.removeExtraField(ZIP64_EXTRA_HEADER_ID)
            } catch (_: Exception) {
                // Not present
            }
        }
        val gpb = orig.generalPurposeBit?.clone() as? GeneralPurposeBit ?: GeneralPurposeBit()
        // Never carry over a stale data-descriptor bit when writing known sizes/raw entries.
        gpb.useDataDescriptor(false)
        clone.generalPurposeBit = gpb
        return clone
    }

    companion object {
        private val ZIP64_EXTRA_HEADER_ID = ZipShort(0x0001)
    }

    private fun computeCrc32(bytes: ByteArray): Long {
        val crc = CRC32()
        crc.update(bytes)
        return crc.value
    }

    private fun computeSizeAndCrc(file: Path): FileStats {
        val crc = CRC32()
        var size = 0L
        val buf = ByteArray(64 * 1024)
        Files.newInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                crc.update(buf, 0, read)
                size += read
            }
        }
        return FileStats(size, crc.value)
    }

    private data class FileStats(val size: Long, val crc32: Long)
    private data class RebuiltChildArchive(val file: Path, val size: Long, val crc32: Long)
}

package com.classwriter.core.verify

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.archive.ArchiveUtils
import com.classwriter.core.model.ArchivePatchEntry
import com.classwriter.core.model.PatchOperationType
import com.classwriter.core.model.SignaturePolicy
import org.apache.commons.compress.archivers.zip.ZipFile
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.util.CheckClassAdapter
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Manifest
import java.util.zip.CRC32
import java.util.zip.ZipEntry

enum class VerificationSeverity {
    ERROR,
    WARNING
}

data class VerificationIssue(
    val severity: VerificationSeverity,
    val layer: String,
    val entryPath: String?,
    val message: String
)

data class VerificationReport(
    val passed: Boolean,
    val issues: List<VerificationIssue>,
    val checkedArchiveLayers: Int,
    val checkedClassEntries: Int
) {
    val errors: List<VerificationIssue> get() = issues.filter { it.severity == VerificationSeverity.ERROR }
    val warnings: List<VerificationIssue> get() = issues.filter { it.severity == VerificationSeverity.WARNING }
}

/**
 * Automated Verification Gate run after rebuilding and before unlocking one-click replacement.
 *
 * Intentionally validates ASM bytecode ONLY on newly put/modified .class entries, leaving
 * untouched (potentially encrypted) .class entries undisturbed.
 */
class ArchiveVerifier {

    fun verify(
        originalFile: Path,
        rebuiltFile: Path,
        patches: List<ArchivePatchEntry>,
        signaturePolicy: SignaturePolicy = SignaturePolicy.STRIP_SIGNATURES,
        expectedMaxMajorVersion: Int? = null
    ): VerificationReport {
        val issues = mutableListOf<VerificationIssue>()
        var checkedLayers = 0
        var checkedClasses = 0

        if (!Files.isRegularFile(rebuiltFile)) {
            issues.add(
                VerificationIssue(
                    VerificationSeverity.ERROR,
                    rebuiltFile.fileName.toString(),
                    null,
                    "Rebuilt output file does not exist: $rebuiltFile"
                )
            )
            return VerificationReport(false, issues, 0, 0)
        }

        // Standalone .class verification
        if (rebuiltFile.fileName.toString().endsWith(".class", ignoreCase = true) &&
            patches.all { it.normalizedNestedChain.isEmpty() && it.normalizedEntryPath.isEmpty() }
        ) {
            val bytes = Files.readAllBytes(rebuiltFile)
            checkedClasses++
            validateClassBytes(
                bytes = bytes,
                layer = rebuiltFile.fileName.toString(),
                entryPath = rebuiltFile.fileName.toString(),
                expectedMaxMajorVersion = expectedMaxMajorVersion,
                issues = issues
            )
            return VerificationReport(
                passed = issues.none { it.severity == VerificationSeverity.ERROR },
                issues = issues,
                checkedArchiveLayers = 1,
                checkedClassEntries = checkedClasses
            )
        }

        // 1. Verify executable preamble preservation if original had one
        val origPreambleLen = if (Files.isRegularFile(originalFile)) {
            ArchiveUtils.detectPreambleLength(originalFile)
        } else {
            0L
        }
        if (origPreambleLen > 0L) {
            val newPreambleLen = ArchiveUtils.detectPreambleLength(rebuiltFile)
            if (newPreambleLen != origPreambleLen) {
                issues.add(
                    VerificationIssue(
                        VerificationSeverity.ERROR,
                        rebuiltFile.fileName.toString(),
                        null,
                        "Executable JAR preamble length mismatch: expected $origPreambleLen bytes, got $newPreambleLen bytes"
                    )
                )
            } else {
                val origHead = readHeadBytes(originalFile, origPreambleLen.toInt())
                val newHead = readHeadBytes(rebuiltFile, newPreambleLen.toInt())
                if (!origHead.contentEquals(newHead)) {
                    issues.add(
                        VerificationIssue(
                            VerificationSeverity.ERROR,
                            rebuiltFile.fileName.toString(),
                            null,
                            "Executable JAR preamble bytes were altered during rebuild"
                        )
                    )
                }
            }
        }

        // 2. Verify MANIFEST.MF critical attributes from original outer JAR are preserved
        val origManifestHeaders = readCriticalManifestHeaders(originalFile)

        // 3. Recursively verify outer archive and every modified nested archive layer
        val workDir = Files.createTempDirectory("class-writer-verify-")
        try {
            val patchGroups = buildLayerPatchTree(patches)
            val stats = verifyLayerRecursive(
                archivePath = rebuiltFile,
                layerName = rebuiltFile.fileName.toString(),
                isOutermost = true,
                origOuterManifest = origManifestHeaders,
                node = patchGroups,
                signaturePolicy = signaturePolicy,
                expectedMaxMajorVersion = expectedMaxMajorVersion,
                workDir = workDir,
                issues = issues
            )
            checkedLayers = stats.layers
            checkedClasses = stats.classes
        } catch (ex: Exception) {
            issues.add(
                VerificationIssue(
                    VerificationSeverity.ERROR,
                    rebuiltFile.fileName.toString(),
                    null,
                    "Failed to open/verify rebuilt archive: ${ex.message}"
                )
            )
        } finally {
            ArchiveInspector.deleteRecursivelyQuietly(workDir)
        }

        // 4. Also verify with JDK java.util.zip.ZipFile so standard JVM classloaders can definitely read it
        try {
            java.util.zip.ZipFile(rebuiltFile.toFile()).use { jdkZip ->
                if (jdkZip.size() <= 0) {
                    issues.add(
                        VerificationIssue(
                            VerificationSeverity.ERROR,
                            rebuiltFile.fileName.toString(),
                            null,
                            "Rebuilt archive appears empty when opened by JDK ZipFile"
                        )
                    )
                }
            }
        } catch (ex: Exception) {
            issues.add(
                VerificationIssue(
                    VerificationSeverity.ERROR,
                    rebuiltFile.fileName.toString(),
                    null,
                    "JDK ZipFile failed to open rebuilt archive: ${ex.message}"
                )
            )
        }

        return VerificationReport(
            passed = issues.none { it.severity == VerificationSeverity.ERROR },
            issues = issues,
            checkedArchiveLayers = checkedLayers,
            checkedClassEntries = checkedClasses
        )
    }

    private fun verifyLayerRecursive(
        archivePath: Path,
        layerName: String,
        isOutermost: Boolean,
        origOuterManifest: Map<String, String>?,
        node: LayerPatchNode,
        signaturePolicy: SignaturePolicy,
        expectedMaxMajorVersion: Int?,
        workDir: Path,
        issues: MutableList<VerificationIssue>
    ): VerifyStats {
        var layers = 1
        var classes = 0

        ZipFile(archivePath.toFile()).use { zip ->
            // Check residual signatures on modified layer
            val remainingSigs = ArchiveUtils.detectSignatureFiles(zip)
            if (remainingSigs.isNotEmpty()) {
                val severity = if (signaturePolicy == SignaturePolicy.STRIP_SIGNATURES) {
                    VerificationSeverity.ERROR
                } else {
                    VerificationSeverity.WARNING
                }
                issues.add(
                    VerificationIssue(
                        severity,
                        layerName,
                        remainingSigs.first(),
                        "Modified layer still contains signature files: ${remainingSigs.joinToString(", ")}"
                    )
                )
            }

            // Check Spring Boot / WAR nested JAR STORED requirement across this layer
            val entries = zip.entriesInPhysicalOrder
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                if (!entry.isDirectory && ArchiveUtils.shouldDefaultToStored(name)) {
                    if (entry.method != ZipEntry.STORED || entry.size != entry.compressedSize) {
                        issues.add(
                            VerificationIssue(
                                VerificationSeverity.ERROR,
                                layerName,
                                name,
                                "Nested JAR '$name' MUST be STORED without compression (found method=${entry.method}, size=${entry.size}, compressed=${entry.compressedSize})"
                            )
                        )
                    }
                }
            }

            // Check outer manifest critical attributes
            if (isOutermost && origOuterManifest != null) {
                val newManifestHeaders = readCriticalManifestHeaders(zip)
                if (newManifestHeaders == null) {
                    issues.add(
                        VerificationIssue(
                            VerificationSeverity.ERROR,
                            layerName,
                            "META-INF/MANIFEST.MF",
                            "META-INF/MANIFEST.MF was present in original archive but is missing in rebuilt archive"
                        )
                    )
                } else {
                    for ((key, expectedVal) in origOuterManifest) {
                        val actualVal = newManifestHeaders[key]
                        if (actualVal != expectedVal) {
                            issues.add(
                                VerificationIssue(
                                    VerificationSeverity.ERROR,
                                    layerName,
                                    "META-INF/MANIFEST.MF",
                                    "Manifest attribute '$key' changed: expected '$expectedVal', got '$actualVal'"
                                )
                            )
                        }
                    }
                }
            }

            // Verify CRC32 of all entries in inner modified layers, and of all patched/manifest entries in outer layer
            val entriesToCrcCheck = if (!isOutermost) {
                val all = mutableListOf<String>()
                val e = zip.entriesInPhysicalOrder
                while (e.hasMoreElements()) {
                    val item = e.nextElement()
                    if (!item.isDirectory) all.add(item.name)
                }
                all
            } else {
                (node.directPatches.keys + node.children.keys + listOf("META-INF/MANIFEST.MF")).distinct()
            }

            for (entryName in entriesToCrcCheck) {
                val entry = zip.getEntry(entryName) ?: continue
                if (entry.isDirectory) continue
                val computedCrc = computeStreamCrc(zip, entry)
                if (entry.crc != -1L && computedCrc != entry.crc) {
                    issues.add(
                        VerificationIssue(
                            VerificationSeverity.ERROR,
                            layerName,
                            entryName,
                            "CRC32 mismatch for '$entryName': header=${entry.crc}, actual=$computedCrc"
                        )
                    )
                }
            }

            // Verify every direct patch was accurately applied
            for ((entryPath, patch) in node.directPatches) {
                val entry = zip.getEntry(entryPath)
                when (patch.operation) {
                    PatchOperationType.DELETE -> {
                        if (entry != null) {
                            issues.add(
                                VerificationIssue(
                                    VerificationSeverity.ERROR,
                                    layerName,
                                    entryPath,
                                    "Deleted entry '$entryPath' still exists in rebuilt archive"
                                )
                            )
                        }
                    }
                    PatchOperationType.PUT -> {
                        if (entry == null) {
                            issues.add(
                                VerificationIssue(
                                    VerificationSeverity.ERROR,
                                    layerName,
                                    entryPath,
                                    "Patched entry '$entryPath' missing from rebuilt archive"
                                )
                            )
                        } else {
                            val actualBytes = ArchiveInspector.readAllBytes(zip, entry)
                            if (!actualBytes.contentEquals(patch.bytes!!)) {
                                issues.add(
                                    VerificationIssue(
                                        VerificationSeverity.ERROR,
                                        layerName,
                                        entryPath,
                                        "Rebuilt entry bytes do not match patched payload for '$entryPath'"
                                    )
                                )
                            } else if (entryPath.endsWith(".class", ignoreCase = true)) {
                                classes++
                                validateClassBytes(
                                    bytes = actualBytes,
                                    layer = layerName,
                                    entryPath = entryPath,
                                    expectedMaxMajorVersion = expectedMaxMajorVersion,
                                    issues = issues
                                )
                            }
                        }
                    }
                }
            }

            // Recursively verify modified nested archives
            for ((nestedName, childNode) in node.children) {
                val nestedEntry = zip.getEntry(nestedName)
                if (nestedEntry == null) {
                    issues.add(
                        VerificationIssue(
                            VerificationSeverity.ERROR,
                            layerName,
                            nestedName,
                            "Modified nested archive '$nestedName' missing from '$layerName'"
                        )
                    )
                    continue
                }
                val extracted = Files.createTempFile(workDir, "verify-nested-", ".jar")
                try {
                    zip.getInputStream(nestedEntry).use { input ->
                        Files.newOutputStream(extracted).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                    // Also confirm JDK ZipFile can open the nested archive
                    java.util.zip.ZipFile(extracted.toFile()).use { /* openable check */ }

                    val childStats = verifyLayerRecursive(
                        archivePath = extracted,
                        layerName = "$layerName!/$nestedName",
                        isOutermost = false,
                        origOuterManifest = null,
                        node = childNode,
                        signaturePolicy = signaturePolicy,
                        expectedMaxMajorVersion = expectedMaxMajorVersion,
                        workDir = workDir,
                        issues = issues
                    )
                    layers += childStats.layers
                    classes += childStats.classes
                } catch (ex: Exception) {
                    issues.add(
                        VerificationIssue(
                            VerificationSeverity.ERROR,
                            "$layerName!/$nestedName",
                            nestedName,
                            "Nested archive '$nestedName' is corrupted or unreadable: ${ex.message}"
                        )
                    )
                } finally {
                    Files.deleteIfExists(extracted)
                }
            }
        }
        return VerifyStats(layers, classes)
    }

    fun validateClassBytes(
        bytes: ByteArray,
        layer: String,
        entryPath: String,
        expectedMaxMajorVersion: Int?,
        issues: MutableList<VerificationIssue>
    ) {
        if (bytes.size < 8) {
            issues.add(
                VerificationIssue(
                    VerificationSeverity.ERROR,
                    layer,
                    entryPath,
                    "Class file is truncated (${bytes.size} bytes)"
                )
            )
            return
        }
        val magic = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        if (magic != 0xCAFEBABE.toInt()) {
            issues.add(
                VerificationIssue(
                    VerificationSeverity.ERROR,
                    layer,
                    entryPath,
                    "Invalid JVM class magic header: 0x${magic.toUInt().toString(16).uppercase()}"
                )
            )
            return
        }
        val majorVersion = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
        if (expectedMaxMajorVersion != null && majorVersion > expectedMaxMajorVersion) {
            issues.add(
                VerificationIssue(
                    VerificationSeverity.WARNING,
                    layer,
                    entryPath,
                    "New class bytecode version ($majorVersion / ${majorVersionToJava(majorVersion)}) " +
                        "is higher than target baseline ($expectedMaxMajorVersion / ${majorVersionToJava(expectedMaxMajorVersion)}). " +
                        "Target runtime JVM may throw UnsupportedClassVersionError."
                )
            )
        }
        try {
            val reader = ClassReader(bytes)
            val node = ClassNode()
            reader.accept(CheckClassAdapter(node, false), 0)
        } catch (ex: Exception) {
            issues.add(
                VerificationIssue(
                    VerificationSeverity.ERROR,
                    layer,
                    entryPath,
                    "ASM bytecode validation failed for '$entryPath': ${ex.message}"
                )
            )
        }
    }

    private fun computeStreamCrc(zip: ZipFile, entry: org.apache.commons.compress.archivers.zip.ZipArchiveEntry): Long {
        val crc = CRC32()
        val buf = ByteArray(64 * 1024)
        zip.getInputStream(entry).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                crc.update(buf, 0, read)
            }
        }
        return crc.value
    }

    private fun readHeadBytes(file: Path, length: Int): ByteArray {
        val result = ByteArray(length)
        Files.newInputStream(file).use { input ->
            var offset = 0
            while (offset < length) {
                val read = input.read(result, offset, length - offset)
                if (read <= 0) break
                offset += read
            }
        }
        return result
    }

    private fun readCriticalManifestHeaders(file: Path): Map<String, String>? {
        if (!Files.isRegularFile(file)) return null
        return try {
            ZipFile(file.toFile()).use { readCriticalManifestHeaders(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun readCriticalManifestHeaders(zip: ZipFile): Map<String, String>? {
        val entry = zip.getEntry("META-INF/MANIFEST.MF") ?: return null
        val manifest = zip.getInputStream(entry).use { Manifest(it) }
        val keys = listOf(
            "Main-Class",
            "Start-Class",
            "Spring-Boot-Version",
            "Spring-Boot-Classes",
            "Spring-Boot-Lib",
            "Multi-Release"
        )
        val result = LinkedHashMap<String, String>()
        for (k in keys) {
            val v = manifest.mainAttributes.getValue(k)
            if (v != null) result[k] = v
        }
        return result
    }

    private fun buildLayerPatchTree(patches: List<ArchivePatchEntry>): LayerPatchNode {
        val root = LayerPatchNode()
        for (patch in patches) {
            var current = root
            for (nested in patch.normalizedNestedChain) {
                current = current.children.computeIfAbsent(nested) { LayerPatchNode() }
            }
            current.directPatches[patch.normalizedEntryPath] = patch
        }
        return root
    }

    private class LayerPatchNode {
        val directPatches = LinkedHashMap<String, ArchivePatchEntry>()
        val children = LinkedHashMap<String, LayerPatchNode>()
    }

    private data class VerifyStats(val layers: Int, val classes: Int)

    companion object {
        fun majorVersionToJava(major: Int): String = when (major) {
            49 -> "Java 5"
            50 -> "Java 6"
            51 -> "Java 7"
            52 -> "Java 8"
            53 -> "Java 9"
            54 -> "Java 10"
            55 -> "Java 11"
            56 -> "Java 12"
            57 -> "Java 13"
            58 -> "Java 14"
            59 -> "Java 15"
            60 -> "Java 16"
            61 -> "Java 17"
            62 -> "Java 18"
            63 -> "Java 19"
            64 -> "Java 20"
            65 -> "Java 21"
            else -> if (major > 65) "Java ${major - 44}" else "major $major"
        }
    }
}

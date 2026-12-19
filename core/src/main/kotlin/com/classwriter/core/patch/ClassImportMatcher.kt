package com.classwriter.core.patch

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.bytecode.ClassMetadata
import com.classwriter.core.bytecode.ClassMetadataInspector
import com.classwriter.core.model.ArchiveTarget
import java.nio.file.Files
import java.nio.file.Path

data class ClassImportItem(
    val sourceFile: Path,
    val bytes: ByteArray,
    val metadata: ClassMetadata,
    val matchedTargets: List<ArchiveTarget>,
    val selectedTarget: ArchiveTarget?,
    val isNewEntry: Boolean,
    val versionWarning: String? = null
)

/**
 * Resolves externally supplied .class hotfix files (e.g., from product support) against a target
 * JAR or nested fat JAR, automatically matching their exact nested path and inferring destinations
 * for newly introduced inner/helper classes from sibling matched classes.
 */
object ClassImportMatcher {

    fun matchClassFiles(
        outerArchive: Path,
        classFiles: List<Path>,
        preferredNestedChain: List<String>? = null,
        preferredEntryPrefix: String? = null
    ): List<ClassImportItem> {
        val rawItems = classFiles.map { file ->
            val bytes = Files.readAllBytes(file)
            val meta = ClassMetadataInspector.inspect(bytes)
            val matches = if (meta.isValidClassFile && meta.internalName != null) {
                ArchiveInspector.findClassLocations(outerArchive, meta.internalName)
            } else {
                emptyList()
            }
            Triple(file, bytes, Pair(meta, matches))
        }

        // Learn default destination (nestedChain + entryPrefix) from any matched classes in this batch
        var inferredChain: List<String>? = preferredNestedChain
        var inferredPrefix: String? = preferredEntryPrefix
        if (inferredChain == null) {
            for ((_, _, pair) in rawItems) {
                val (meta, matches) = pair
                if (matches.size == 1 && meta.internalName != null) {
                    inferredChain = matches[0].normalizedNestedChain
                    inferredPrefix = ClassMetadataInspector.extractEntryPrefix(
                        matches[0].normalizedEntryPath,
                        meta.internalName
                    )
                    break
                }
            }
        }

        val baselineVersions = HashMap<List<String>, Int?>()

        return rawItems.map { (file, bytes, pair) ->
            val (meta, matches) = pair
            val selected: ArchiveTarget?
            val isNew: Boolean

            when {
                !meta.isValidClassFile || meta.internalName == null -> {
                    selected = null
                    isNew = false
                }
                matches.size == 1 -> {
                    selected = matches[0]
                    isNew = false
                }
                matches.size > 1 -> {
                    val byPreferred = if (preferredNestedChain != null) {
                        matches.firstOrNull { it.normalizedNestedChain == preferredNestedChain }
                    } else {
                        null
                    }
                    selected = byPreferred ?: matches.first()
                    isNew = false
                }
                else -> {
                    // Brand-new class (e.g. newly introduced Foo$2.class or helper class)
                    val chain = inferredChain ?: emptyList()
                    val prefix = inferredPrefix ?: ""
                    selected = if (outerArchive.fileName.toString().endsWith(".class", ignoreCase = true)) {
                        ArchiveTarget(outerArchive)
                    } else {
                        ArchiveTarget(
                            outerFile = outerArchive,
                            nestedChain = chain,
                            entryPath = "$prefix${meta.internalName}.class"
                        )
                    }
                    isNew = true
                }
            }

            val warning = if (meta.isValidClassFile && selected != null) {
                val baseline = baselineVersions.computeIfAbsent(selected.normalizedNestedChain) { chain ->
                    ClassMetadataInspector.inferBaselineMajorVersion(outerArchive, chain)
                }
                if (baseline != null && meta.majorVersion > baseline) {
                    "Imported class is ${meta.javaVersionLabel} (major ${meta.majorVersion}), " +
                        "higher than target archive baseline (${com.classwriter.core.verify.ArchiveVerifier.majorVersionToJava(baseline)})"
                } else {
                    null
                }
            } else {
                meta.parseError
            }

            ClassImportItem(
                sourceFile = file,
                bytes = bytes,
                metadata = meta,
                matchedTargets = matches,
                selectedTarget = selected,
                isNewEntry = isNew,
                versionWarning = warning
            )
        }
    }
}

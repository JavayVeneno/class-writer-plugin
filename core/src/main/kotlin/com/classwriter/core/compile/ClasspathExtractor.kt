package com.classwriter.core.compile

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.archive.ArchiveUtils
import com.classwriter.core.model.ArchiveTarget
import org.apache.commons.compress.archivers.zip.ZipFile
import java.nio.file.Files
import java.nio.file.Path

/**
 * Extracts and caches compile-time classpath entries from regular JARs, Spring Boot fat JARs
 * (BOOT-INF/classes + BOOT-INF/lib jars), WARs (WEB-INF/classes + WEB-INF/lib jars), and deeper nested JARs.
 */
class ClasspathExtractor(private val cacheBaseDir: Path) {

    fun extractClasspath(
        target: ArchiveTarget,
        extraClasspath: List<Path> = emptyList()
    ): List<Path> {
        val result = LinkedHashSet<Path>()
        val outer = target.outerFile.toAbsolutePath().normalize()

        if (target.isStandaloneClass) {
            val parent = outer.parent
            if (parent != null) result.add(parent)
            result.addAll(extraClasspath.filter { Files.exists(it) })
            return result.toList()
        }

        if (!Files.isRegularFile(outer)) {
            result.addAll(extraClasspath.filter { Files.exists(it) })
            return result.toList()
        }

        val size = Files.size(outer)
        val mtime = Files.getLastModifiedTime(outer).toMillis()
        val key = ArchiveUtils.sha256("$outer|$size|$mtime|${target.normalizedNestedChain.joinToString("!/")}".toByteArray())
            .substring(0, 16)
        val cacheDir = cacheBaseDir.resolve("cp-$key")
        val marker = cacheDir.resolve(".complete")

        if (!Files.isRegularFile(marker)) {
            Files.createDirectories(cacheDir)
            populateCache(outer, target.normalizedNestedChain, cacheDir)
            Files.writeString(marker, "ok")
        }

        // 1. Target nested layer first (most specific)
        val targetLayerJar = cacheDir.resolve("target-layer.jar")
        if (Files.isRegularFile(targetLayerJar)) {
            result.add(targetLayerJar)
        }

        // 2. Extracted classes directories (BOOT-INF/classes, WEB-INF/classes)
        val bootClasses = cacheDir.resolve("BOOT-INF-classes")
        if (Files.isDirectory(bootClasses)) result.add(bootClasses)
        val webClasses = cacheDir.resolve("WEB-INF-classes")
        if (Files.isDirectory(webClasses)) result.add(webClasses)

        // 3. Extracted lib JARs (BOOT-INF/lib, WEB-INF/lib, nested libs)
        val libsDir = cacheDir.resolve("libs")
        if (Files.isDirectory(libsDir)) {
            Files.list(libsDir).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar", ignoreCase = true) }
                    .sorted()
                    .forEach { result.add(it) }
            }
        }

        // 4. Outer JAR itself (covers regular JARs and root classes)
        result.add(outer)

        // 5. Caller-provided project/module classpath
        for (p in extraClasspath) {
            if (Files.exists(p)) result.add(p.toAbsolutePath().normalize())
        }

        return result.toList()
    }

    private fun populateCache(outerFile: Path, nestedChain: List<String>, cacheDir: Path) {
        val libsDir = cacheDir.resolve("libs")
        ZipFile(outerFile.toFile()).use { zip ->
            val entries = zip.entriesInPhysicalOrder
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                when {
                    name.startsWith("BOOT-INF/classes/") -> {
                        val rel = name.removePrefix("BOOT-INF/classes/")
                        extractFile(zip, entry, cacheDir.resolve("BOOT-INF-classes").resolve(rel))
                    }
                    name.startsWith("WEB-INF/classes/") -> {
                        val rel = name.removePrefix("WEB-INF/classes/")
                        extractFile(zip, entry, cacheDir.resolve("WEB-INF-classes").resolve(rel))
                    }
                    (name.startsWith("BOOT-INF/lib/") || name.startsWith("WEB-INF/lib/")) &&
                        name.endsWith(".jar", ignoreCase = true) -> {
                        val fileName = name.substringAfterLast('/')
                        extractFile(zip, entry, libsDir.resolve(fileName))
                    }
                }
            }
        }

        // Also extract the exact target nested archive layer (handles 2+ level nesting or custom nested path)
        if (nestedChain.isNotEmpty()) {
            val workDir = Files.createTempDirectory("class-writer-cp-nest-")
            try {
                var current = outerFile
                for ((idx, nested) in nestedChain.withIndex()) {
                    val next = if (idx == nestedChain.lastIndex) {
                        cacheDir.resolve("target-layer.jar")
                    } else {
                        workDir.resolve("layer-$idx.jar")
                    }
                    ZipFile(current.toFile()).use { z ->
                        val e = z.getEntry(nested)
                            ?: throw IllegalArgumentException("Nested archive '$nested' not found")
                        extractFile(z, e, next)
                    }
                    current = next
                }
            } finally {
                ArchiveInspector.deleteRecursivelyQuietly(workDir)
            }
        }
    }

    private fun extractFile(
        zip: ZipFile,
        entry: org.apache.commons.compress.archivers.zip.ZipArchiveEntry,
        dest: Path
    ) {
        val normalizedDest = dest.toAbsolutePath().normalize()
        Files.createDirectories(normalizedDest.parent)
        zip.getInputStream(entry).use { input ->
            Files.newOutputStream(normalizedDest).use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        }
    }
}

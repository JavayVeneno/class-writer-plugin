package com.classwriter.plugin.service

import com.classwriter.core.archive.ArchiveUtils
import com.classwriter.core.bytecode.ClassMetadataInspector
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.BinaryFileDecompiler
import com.intellij.openapi.fileTypes.BinaryFileTypeDecompilers
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.impl.compiled.ClsFileImpl
import java.nio.file.Files
import java.nio.file.Path

/**
 * Extracts clean, un-folded Java source from .class VirtualFiles or raw .class byte arrays
 * using IntelliJ IDEA's built-in Fernflower/Vineflower decompiler (completely unaffected by
 * class-reader-plugin's FoldRegion visual overlays).
 */
object DecompileHelper {

    fun decompileVirtualFile(project: Project, virtualFile: VirtualFile): String? {
        return ApplicationManager.getApplication().runReadAction<String?> {
            // 1. Prefer BinaryFileDecompiler directly on the VirtualFile (cleanest raw decompiled text)
            val decompiler: BinaryFileDecompiler? = BinaryFileTypeDecompilers.getInstance()
                .forFileType(virtualFile.fileType)
            if (decompiler != null) {
                try {
                    val text = decompiler.decompile(virtualFile).toString()
                    if (text.isNotBlank()) return@runReadAction text
                } catch (_: Exception) {
                    // Fallback to PSI mirror
                }
            }
            // 2. Fallback to ClsFileImpl.getMirror()
            val psiFile = PsiManager.getInstance(project).findFile(virtualFile)
            val mirror = when (psiFile) {
                is ClsFileImpl -> psiFile.mirror as? PsiJavaFile
                is PsiJavaFile -> psiFile
                else -> null
            }
            mirror?.text
        }
    }

    /**
     * Decompiles arbitrary .class bytes (for nested JAR classes or newly imported .class files
     * in Diff preview) by caching them to a temp local .class file and invoking IDEA's built-in decompiler.
     */
    fun decompileBytes(project: Project, bytes: ByteArray, cacheRootDir: Path): String {
        val meta = ClassMetadataInspector.inspect(bytes)
        if (!meta.isValidClassFile) {
            return "// Unable to decompile: ${meta.parseError ?: "non-standard/encrypted bytecode (magic=${meta.magicHex})"}\n"
        }
        val simpleName = (meta.simpleName ?: "UnknownClass").replace(Regex("[^a-zA-Z0-9_\$]"), "_")
        val hash = ArchiveUtils.sha256(bytes).substring(0, 16)
        val dir = cacheRootDir.resolve("decompile-cache").resolve(hash)
        val tempClassFile = dir.resolve("$simpleName.class")
        if (!Files.isRegularFile(tempClassFile)) {
            Files.createDirectories(dir)
            Files.write(tempClassFile, bytes)
        }
        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(tempClassFile)
            ?: return "// Failed to load cached class file into VFS: $tempClassFile\n"
        return decompileVirtualFile(project, vFile)
            ?: "// IDEA decompiler returned empty output for ${meta.fqn ?: simpleName}\n"
    }

    /**
     * Stages a nested JAR's .class bytes into a deterministic local .class file so IDEA can open it
     * natively in a tab (and work seamlessly with class-reader-plugin if also installed).
     */
    fun stageNestedClassForViewing(bytes: ByteArray, targetKey: String, simpleFileName: String, cacheRootDir: Path): VirtualFile? {
        val hash = ArchiveUtils.sha256("$targetKey|${ArchiveUtils.sha256(bytes)}".toByteArray()).substring(0, 16)
        val safeName = simpleFileName.substringAfterLast('/').ifBlank { "Class.class" }
        val dir = cacheRootDir.resolve("nested-view").resolve(hash)
        val file = dir.resolve(safeName)
        Files.createDirectories(dir)
        Files.write(file, bytes)
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)
    }
}

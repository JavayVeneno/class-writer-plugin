package com.classwriter.plugin.service

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.archive.ArchiveUtils
import com.classwriter.core.archive.NestedJarRebuilder
import com.classwriter.core.bytecode.ClassMetadata
import com.classwriter.core.bytecode.ClassMetadataInspector
import com.classwriter.core.compile.ClasspathExtractor
import com.classwriter.core.compile.CompileRequest
import com.classwriter.core.compile.CompileResult
import com.classwriter.core.compile.CompilerGuidedSourceFixer
import com.classwriter.core.compile.DecompiledSourceSanitizer
import com.classwriter.core.compile.ExternalJavacCompiler
import com.classwriter.core.model.ArchivePatchEntry
import com.classwriter.core.model.ArchiveTarget
import com.classwriter.core.model.PatchOperationType
import com.classwriter.core.model.PatchSession
import com.classwriter.core.model.RebuildOptions
import com.classwriter.core.model.RebuildResult
import com.classwriter.core.model.SignaturePolicy
import com.classwriter.core.model.SignedArchiveException
import com.classwriter.core.patch.JavassistMethodPatcher
import com.classwriter.core.patch.MethodPatchRequest
import com.classwriter.core.patch.MethodPatchResult
import com.classwriter.core.replace.BackupManager
import com.classwriter.core.replace.BackupRecord
import com.classwriter.core.replace.ReplaceResult
import com.classwriter.core.replace.RollbackResult
import com.classwriter.core.replace.SafeJarReplacer
import com.classwriter.core.verify.ArchiveVerifier
import com.classwriter.core.verify.VerificationReport
import com.classwriter.plugin.settings.ClassWriterSettings
import com.classwriter.plugin.ui.BuildResultDialog
import com.classwriter.plugin.ui.CompileErrorDialog
import com.classwriter.plugin.ui.ImportClassDialog
import com.classwriter.plugin.ui.MethodPatchDialog
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.ide.actions.RevealFileAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.OrderEnumerator
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.JarFileSystem
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotifications
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

data class EditWorkspaceContext(
    val workspaceFile: Path,
    val target: ArchiveTarget,
    val originalBytes: ByteArray,
    val metadata: ClassMetadata,
    val decompiledOriginalSource: String,
    var targetJavaVersion: Int?
)

data class ResourceWorkspaceContext(
    val workspaceFile: Path,
    val target: ArchiveTarget,
    val originalText: String
)

data class BuiltArchiveInfo(
    val outerFile: Path,
    val outputFile: Path,
    val rebuildResult: RebuildResult,
    val verificationReport: VerificationReport,
    val modifiedEntries: List<String>,
    val timestampMs: Long = System.currentTimeMillis()
)

@Service(Service.Level.PROJECT)
class ClassWriterProjectService(private val project: Project) : Disposable {

    private val sessions = ConcurrentHashMap<Path, PatchSession>()
    private val workspaces = ConcurrentHashMap<Path, EditWorkspaceContext>()
    private val resourceWorkspaces = ConcurrentHashMap<Path, ResourceWorkspaceContext>()
    private val lastBuiltOutputs = ConcurrentHashMap<Path, BuiltArchiveInfo>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val rebuilder = NestedJarRebuilder()
    private val verifier = ArchiveVerifier()
    private val compiler = ExternalJavacCompiler()
    private val sourceFixer = CompilerGuidedSourceFixer(compiler)
    private val methodPatcher = JavassistMethodPatcher()

    fun addChangeListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun fireStateChanged() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            EditorNotifications.getInstance(project).updateAllNotifications()
            listeners.forEach {
                try {
                    it()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun getBackupManager(): BackupManager =
        BackupManager(ClassWriterSettings.getInstance().resolveBackupDir())

    fun getOrCreateSession(outerFile: Path): PatchSession {
        val normalized = outerFile.toAbsolutePath().normalize()
        return sessions.computeIfAbsent(normalized) { PatchSession(it) }
    }

    fun getSession(outerFile: Path): PatchSession? =
        sessions[outerFile.toAbsolutePath().normalize()]

    fun getAllSessions(): List<PatchSession> =
        sessions.values.filter { !it.isEmpty() }.sortedBy { it.outerFile.toString() }

    fun getLastBuilt(outerFile: Path): BuiltArchiveInfo? =
        lastBuiltOutputs[outerFile.toAbsolutePath().normalize()]

    fun getWorkspaceContext(file: VirtualFile): EditWorkspaceContext? {
        val path = try {
            Paths.get(file.path).toAbsolutePath().normalize()
        } catch (_: Exception) {
            return null
        }
        return workspaces[path]
    }

    fun getResourceWorkspaceContext(file: VirtualFile): ResourceWorkspaceContext? {
        val path = try {
            Paths.get(file.path).toAbsolutePath().normalize()
        } catch (_: Exception) {
            return null
        }
        return resourceWorkspaces[path]
    }

    fun resolveArchiveTarget(file: VirtualFile): ArchiveTarget? {
        file.getUserData(ARCHIVE_TARGET_KEY)?.let { return it }
        if (!file.extension.equals("class", ignoreCase = true)) return null
        return when (file.fileSystem) {
            is JarFileSystem -> ArchiveTarget.parse(file.path)
            is LocalFileSystem -> ArchiveTarget(Paths.get(file.path).toAbsolutePath().normalize())
            else -> ArchiveTarget.parse(file.path)
        }
    }

    /**
     * Opens a .class entry (including from a deeply nested JAR) in IDEA's native read-only editor
     * with its ArchiveTarget attached so our top notification bar and class-reader-plugin both work on it.
     */
    fun openNestedClassInEditor(target: ArchiveTarget) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "加载 Class: ${target.displayPath()}", true) {
            override fun run(indicator: ProgressIndicator) {
                val bytes = ArchiveInspector.readEntryBytes(target)
                if (bytes == null) {
                    notify("无法读取目标 Class: ${target.displayPath()}", NotificationType.ERROR)
                    return
                }
                val cacheRoot = ClassWriterSettings.getInstance().resolveWorkRootDir()
                val vFile = if (!target.isNested && !target.isStandaloneClass) {
                    JarFileSystem.getInstance().refreshAndFindFileByPath(
                        "${target.outerFile.toAbsolutePath().normalize().toString().replace('\\', '/')}!/${target.normalizedEntryPath}"
                    ) ?: DecompileHelper.stageNestedClassForViewing(
                        bytes, target.fullDisplayPath(), target.normalizedEntryPath, cacheRoot
                    )
                } else if (target.isStandaloneClass) {
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target.outerFile)
                } else {
                    DecompileHelper.stageNestedClassForViewing(
                        bytes, target.fullDisplayPath(), target.normalizedEntryPath, cacheRoot
                    )
                }

                if (vFile == null) {
                    notify("无法打开文件: ${target.displayPath()}", NotificationType.ERROR)
                    return
                }
                vFile.putUserData(ARCHIVE_TARGET_KEY, target)
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) {
                        FileEditorManager.getInstance(project).openFile(vFile, true)
                        EditorNotifications.getInstance(project).updateNotifications(vFile)
                    }
                }
            }
        })
    }

    /**
     * Entry B: Extracts pure decompiled Java source for [target] into an isolated editable .java workspace.
     */
    fun openEditableSource(target: ArchiveTarget, sourceVirtualFile: VirtualFile? = null) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "准备可编辑源码: ${target.displayPath()}", true) {
            override fun run(indicator: ProgressIndicator) {
                val origBytes = ArchiveInspector.readEntryBytes(target)
                if (origBytes == null) {
                    notify("无法读取目标 Class 字节码: ${target.displayPath()}", NotificationType.ERROR)
                    return
                }
                val meta = ClassMetadataInspector.inspect(origBytes)
                val cacheRoot = ClassWriterSettings.getInstance().resolveWorkRootDir()

                val rawDecompiled: String = when {
                    sourceVirtualFile != null && !meta.isEncryptedOrNonStandard -> {
                        DecompileHelper.decompileVirtualFile(project, sourceVirtualFile)
                            ?: DecompileHelper.decompileBytes(project, origBytes, cacheRoot)
                    }
                    else -> DecompileHelper.decompileBytes(project, origBytes, cacheRoot)
                }
                val sanitized = DecompiledSourceSanitizer.sanitize(rawDecompiled)
                val decompiled = sanitized.sanitizedSource

                val classFqn = meta.fqn ?: inferFqnFromTarget(target)
                val simpleName = classFqn.substringAfterLast('.').substringBefore('$').ifBlank { "PatchedClass" }
                val pkgPath = classFqn.substringBeforeLast('.', "").replace('.', '/')

                val sessionHash = ArchiveUtils.sha256(target.fullDisplayPath().toByteArray()).substring(0, 12)
                val workspaceRoot = cacheRoot.resolve("workspaces").resolve(sessionHash)
                val javaFile = if (pkgPath.isNotEmpty()) {
                    workspaceRoot.resolve(pkgPath).resolve("$simpleName.java")
                } else {
                    workspaceRoot.resolve("$simpleName.java")
                }.toAbsolutePath().normalize()

                Files.createDirectories(javaFile.parent)
                // Always refresh workspace from latest decompiled source if not currently open & modified
                Files.writeString(javaFile, decompiled, StandardCharsets.UTF_8)

                val targetJavaVer = meta.javaReleaseNumber
                    ?: ClassMetadataInspector.inferBaselineMajorVersion(target.outerFile, target.normalizedNestedChain)
                        ?.let { if (it >= 49) it - 44 else null }

                val ctx = EditWorkspaceContext(
                    workspaceFile = javaFile,
                    target = target,
                    originalBytes = origBytes,
                    metadata = meta,
                    decompiledOriginalSource = decompiled,
                    targetJavaVersion = targetJavaVer
                )
                workspaces[javaFile] = ctx

                val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(javaFile)
                if (vFile == null) {
                    notify("无法加载临时编辑文件到 IDEA: $javaFile", NotificationType.ERROR)
                    return
                }
                VfsUtil.markDirtyAndRefresh(false, false, false, vFile)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    FileEditorManager.getInstance(project).openFile(vFile, true)
                    EditorNotifications.getInstance(project).updateNotifications(vFile)
                    if (sanitized.fixesApplied.isNotEmpty()) {
                        val preview = sanitized.fixesApplied.distinct().take(3).joinToString(", ")
                        notify(
                            "已自动修复 ${sanitized.fixesApplied.size} 处 Fernflower 反编译语法缺陷（如 $preview）。",
                            NotificationType.INFORMATION
                        )
                    }
                    if (meta.isEncryptedOrNonStandard) {
                        notify(
                            "检测到目标 Class 非标准字节码 (${meta.magicHex})。若反编译不可读，可直接粘贴代码片段并配合自定义 JDK 编译，或使用「直接替换 .class」。",
                            NotificationType.WARNING
                        )
                    }
                }
            }
        })
    }

    /**
     * Compiles an edited workspace .java file with the configured Project SDK or custom decrypting JDK,
     * synchronizes owned inner classes ($*.class), and stages outputs into the target archive's PatchSession.
     */
    fun compileWorkspaceAndStage(workspaceFile: Path, buildImmediately: Boolean) {
        val normalized = workspaceFile.toAbsolutePath().normalize()
        val ctx = workspaces[normalized]
        if (ctx == null) {
            notify("未找到该编辑工作区对应的目标 Class 元信息。", NotificationType.ERROR)
            return
        }

        ApplicationManager.getApplication().invokeAndWait {
            FileDocumentManager.getInstance().saveAllDocuments()
        }

        val editedSource = try {
            Files.readString(normalized, StandardCharsets.UTF_8)
        } catch (ex: Exception) {
            notify("读取源码失败: ${ex.message}", NotificationType.ERROR)
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "编译 ${ctx.target.displayPath()}", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在组装 Classpath 并调用 javac 编译..."

                val settings = ClassWriterSettings.getInstance()
                val jdkHome = resolveConfiguredJdkHome(settings)
                val projectCp = collectProjectClasspath()
                val extractor = ClasspathExtractor(settings.resolveWorkRootDir().resolve("classpath-cache"))
                val fullClasspath = extractor.extractClasspath(ctx.target, projectCp)

                val classFqn = ctx.metadata.fqn ?: inferFqnFromTarget(ctx.target)
                val extraArgs = ExternalJavacCompiler.splitCommandArgs(settings.extraJavacArgs)

                val compileResult: CompileResult = compiler.compile(
                    CompileRequest(
                        sourceCode = editedSource,
                        classFqn = classFqn,
                        classpath = fullClasspath,
                        jdkHome = jdkHome,
                        targetJavaVersion = ctx.targetJavaVersion,
                        useReleaseFlag = settings.useReleaseFlag,
                        emitParameters = ctx.metadata.hasMethodParametersAttr,
                        extraJavacArgs = extraArgs
                    )
                )

                if (!compileResult.success) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            CompileErrorDialog(
                                project = project,
                                service = this@ClassWriterProjectService,
                                ctx = ctx,
                                result = compileResult,
                                buildImmediatelyOnRetry = buildImmediately
                            ).show()
                        }
                    }
                    return
                }

                // Stage all compiled .class files & clean up stale owned inner classes
                val session = getOrCreateSession(ctx.target.outerFile)
                val primaryInternal = ctx.metadata.internalName ?: classFqn.replace('.', '/')

                if (ctx.target.isStandaloneClass) {
                    val primaryRel = "$primaryInternal.class"
                    val primaryCompiled = compileResult.compiledClasses.firstOrNull { it.relativeClassPath == primaryRel }
                        ?: compileResult.compiledClasses.first()
                    session.put(emptyList(), "", primaryCompiled.bytes, "Compiled from ${normalized.fileName}")
                } else {
                    val entryPrefix = ClassMetadataInspector.extractEntryPrefix(ctx.target.normalizedEntryPath, primaryInternal)
                    val oldOwnedInners = ClassMetadataInspector.findOwnedInnerClassEntries(ctx.target, ctx.originalBytes)
                    val newEntryPaths = compileResult.compiledClasses.map { "$entryPrefix${it.relativeClassPath}" }.toSet()

                    for (staleInner in oldOwnedInners) {
                        if (staleInner !in newEntryPaths) {
                            session.delete(ctx.target.normalizedNestedChain, staleInner, "Removed stale inner class")
                        }
                    }
                    for (compiled in compileResult.compiledClasses) {
                        val destEntryPath = "$entryPrefix${compiled.relativeClassPath}"
                        session.put(
                            nestedChain = ctx.target.normalizedNestedChain,
                            entryPath = destEntryPath,
                            bytes = compiled.bytes,
                            sourceDescription = "Compiled (${compileResult.javacExecutable?.fileName ?: "javac"})"
                        )
                    }
                }

                fireStateChanged()
                notify(
                    "编译成功：产出 ${compileResult.compiledClasses.size} 个 .class 文件，已加入 ${ctx.target.outerFile.fileName} 变更队列。",
                    NotificationType.INFORMATION
                )

                if (buildImmediately) {
                    buildPatchedArchive(ctx.target.outerFile)
                }
            }
        })
    }

    /**
     * Entry A: Opens the direct .class file import dialog for [outerFile].
     */
    fun openImportClassDialog(outerFile: Path, preferredTarget: ArchiveTarget? = null) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val dialog = ImportClassDialog(project, this, outerFile.toAbsolutePath().normalize(), preferredTarget)
            dialog.show()
        }
    }

    /**
     * Entry C: Opens the Javassist single-method hot-patch dialog for [target].
     */
    fun openMethodPatchDialog(target: ArchiveTarget) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "读取方法签名: ${target.displayPath()}", true) {
            override fun run(indicator: ProgressIndicator) {
                val bytes = ArchiveInspector.readEntryBytes(target)
                if (bytes == null) {
                    notify("无法读取目标 Class: ${target.displayPath()}", NotificationType.ERROR)
                    return
                }
                val meta = ClassMetadataInspector.inspect(bytes)
                if (!meta.isValidClassFile) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            Messages.showWarningDialog(
                                project,
                                "目标 Class 非标准字节码 (${meta.magicHex})，无法直接应用 Javassist 单方法补丁。\n请使用「直接替换 .class」或配置自定义 JDK 编译。",
                                "Class Writer - 无法解析字节码"
                            )
                        }
                    }
                    return
                }
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) {
                        val dialog = MethodPatchDialog(project, this@ClassWriterProjectService, target, bytes, meta)
                        dialog.show()
                    }
                }
            }
        })
    }

    fun executeMethodPatch(
        target: ArchiveTarget,
        request: MethodPatchRequest,
        buildImmediately: Boolean,
        onComplete: (MethodPatchResult) -> Unit
    ) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "执行 Javassist 单方法补丁: ${request.methodName}", true) {
            override fun run(indicator: ProgressIndicator) {
                val settings = ClassWriterSettings.getInstance()
                val projectCp = collectProjectClasspath()
                val extractor = ClasspathExtractor(settings.resolveWorkRootDir().resolve("classpath-cache"))
                val fullClasspath = extractor.extractClasspath(target, projectCp)

                val result = methodPatcher.patchMethod(request.copy(classpath = fullClasspath))
                val patchedBytes = result.patchedBytes
                if (result.success && patchedBytes != null) {
                    val session = getOrCreateSession(target.outerFile)
                    session.put(
                        target = target,
                        bytes = patchedBytes,
                        sourceDescription = "Javassist ${request.mode}: ${request.methodName}${request.methodDescriptor}"
                    )
                    fireStateChanged()
                    notify(
                        "单方法热补丁成功：${request.methodName}，已加入 ${target.outerFile.fileName} 变更队列。",
                        NotificationType.INFORMATION
                    )
                }
                ApplicationManager.getApplication().invokeLater {
                    onComplete(result)
                    if (result.success && buildImmediately) {
                        buildPatchedArchive(target.outerFile)
                    }
                }
            }
        })
    }

    /**
     * Rebuilds the patched archive losslessly (bottom-up for nested JARs), runs the automated Verification Gate,
     * and presents BuildResultDialog with one-click replacement.
     */
    fun buildPatchedArchive(outerFile: Path, onBuilt: ((BuiltArchiveInfo) -> Unit)? = null) {
        val normalizedOuter = outerFile.toAbsolutePath().normalize()
        val session = getSession(normalizedOuter)
        if (session == null || session.isEmpty()) {
            notify("变更队列为空，没有需要打包的变更。", NotificationType.WARNING)
            return
        }
        val patchesSnapshot = session.listPatches()

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "无损重建并校验 ${normalizedOuter.fileName}", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在自底向上无损重建归档..."

                val settings = ClassWriterSettings.getInstance()
                val outputFile = resolveOutputPath(normalizedOuter, settings)
                var sigPolicy = settings.resolveSignaturePolicy()

                val rebuildResult: RebuildResult = try {
                    rebuilder.rebuild(
                        outerFile = normalizedOuter,
                        patches = patchesSnapshot,
                        outputFile = outputFile,
                        options = RebuildOptions(signaturePolicy = sigPolicy)
                    )
                } catch (signedEx: SignedArchiveException) {
                    val decision = AtomicReference<Int>(Messages.NO)
                    ApplicationManager.getApplication().invokeAndWait {
                        val ans = Messages.showYesNoDialog(
                            project,
                            "检测到待修改的归档层「${signedEx.layerDisplayName}」存在数字签名：\n" +
                                "${signedEx.signatureFiles.joinToString(", ")}\n\n" +
                                "修改内容后若保留原签名，JVM 加载时会抛出 SecurityException。\n" +
                                "是否自动剥离该层签名文件及 MANIFEST.MF 中的 Digest 校验项（完整保留 Main-Class / Start-Class / Spring-Boot 等清单属性）？",
                            "检测到签名 JAR",
                            "剥离签名并继续打包",
                            "取消打包",
                            Messages.getWarningIcon()
                        )
                        decision.set(ans)
                    }
                    if (decision.get() != Messages.YES) {
                        return
                    }
                    sigPolicy = SignaturePolicy.STRIP_SIGNATURES
                    rebuilder.rebuild(
                        outerFile = normalizedOuter,
                        patches = patchesSnapshot,
                        outputFile = outputFile,
                        options = RebuildOptions(signaturePolicy = sigPolicy)
                    )
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            Messages.showErrorDialog(project, "重打包失败：${ex.message}", "Class Writer - 打包失败")
                        }
                    }
                    return
                }

                indicator.text = "正在执行字节码与归档完整性校验..."
                val expectedMaxMajor = inferExpectedMaxMajorVersion(normalizedOuter, patchesSnapshot)
                val report: VerificationReport = verifier.verify(
                    originalFile = normalizedOuter,
                    rebuiltFile = outputFile,
                    patches = patchesSnapshot,
                    signaturePolicy = sigPolicy,
                    expectedMaxMajorVersion = expectedMaxMajor
                )

                val info = BuiltArchiveInfo(
                    outerFile = normalizedOuter,
                    outputFile = outputFile,
                    rebuildResult = rebuildResult,
                    verificationReport = report,
                    modifiedEntries = patchesSnapshot.map {
                        val op = if (it.operation == PatchOperationType.DELETE) "[DEL] " else "[PUT] "
                        op + it.targetKey().ifEmpty { normalizedOuter.fileName.toString() }
                    }
                )
                lastBuiltOutputs[normalizedOuter] = info
                fireStateChanged()

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    onBuilt?.invoke(info)
                    BuildResultDialog(project, this@ClassWriterProjectService, info).show()
                }
            }
        })
    }

    /**
     * One-click atomic replacement with automatic verified backup, Windows lock protection, and IDEA VFS refresh.
     */
    fun replaceOriginalArchive(info: BuiltArchiveInfo, note: String = "") {
        if (!info.verificationReport.passed) {
            Messages.showErrorDialog(
                project,
                "校验门禁未通过，禁止一键替换，请先修复校验错误。",
                "Class Writer - 校验未通过"
            )
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "一键安全替换 ${info.outerFile.fileName}", false) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在备份原文件并执行原子替换..."

                val settings = ClassWriterSettings.getInstance()
                val replacer = SafeJarReplacer(getBackupManager())
                val result = replacer.replace(
                    targetFile = info.outerFile,
                    patchedFile = info.outputFile,
                    modifiedEntries = info.modifiedEntries,
                    note = note.ifBlank { "Class Writer patch (${info.modifiedEntries.size} entries)" },
                    maxBackupsPerTarget = settings.maxBackupsPerTarget,
                    beforeMoveHook = { releaseIdeaArchiveHandles() }
                )

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    when (result) {
                        is ReplaceResult.Success -> {
                            getSession(info.outerFile)?.clear()
                            refreshIdeaVfsForArchive(info.outerFile)
                            fireStateChanged()
                            val backupId = result.backupRecord?.id ?: "N/A"
                            notify(
                                "一键替换成功！原文件已自动备份 (ID: $backupId)，IDEA 视图已同步刷新。",
                                NotificationType.INFORMATION
                            )
                            Messages.showInfoMessage(
                                project,
                                "原文件已安全替换完成：\n${info.outerFile}\n\n" +
                                    "新文件 SHA-256: ${result.newSha256.substring(0, 16)}...\n" +
                                    "原文件自动备份 ID: $backupId\n" +
                                    "（如需还原，随时可在 Class Writer 面板「备份与回滚」中一键恢复）",
                                "Class Writer - 一键替换成功"
                            )
                        }
                        is ReplaceResult.Locked -> {
                            val choice = Messages.showDialog(
                                project,
                                "目标文件当前被占用，未能覆盖（原文件完好无损）：\n${info.outerFile}\n\n" +
                                    "原因：${result.reason}\n\n" +
                                    "新 JAR 已生成至：\n${info.outputFile}\n\n" +
                                    "请先停止正在运行并占用该 JAR 的 Java 进程，然后点击「重试替换」。",
                                "Class Writer - 目标文件被占用",
                                arrayOf("重试替换", "打开新 JAR 所在目录", "取消"),
                                0,
                                Messages.getWarningIcon()
                            )
                            when (choice) {
                                0 -> replaceOriginalArchive(info, note)
                                1 -> RevealFileAction.openFile(info.outputFile)
                            }
                        }
                        is ReplaceResult.Failed -> {
                            Messages.showErrorDialog(
                                project,
                                "替换失败（原文件未被破坏）：\n${result.reason}",
                                "Class Writer - 替换失败"
                            )
                        }
                    }
                }
            }
        })
    }

    fun rollbackBackup(record: BackupRecord) {
        val confirm = Messages.showYesNoDialog(
            project,
            "确认将以下文件回滚到备份版本？\n\n目标文件：${record.originalPath}\n备份 ID：${record.id}\n原 SHA-256：${record.originalSha256.substring(0, 16)}...",
            "Class Writer - 确认一键回滚",
            "确认回滚",
            "取消",
            Messages.getQuestionIcon()
        )
        if (confirm != Messages.YES) return

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "回滚备份 ${record.id}", false) {
            override fun run(indicator: ProgressIndicator) {
                val replacer = SafeJarReplacer(getBackupManager())
                val result = replacer.rollback(record.id, beforeMoveHook = { releaseIdeaArchiveHandles() })
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    when (result) {
                        is RollbackResult.Success -> {
                            refreshIdeaVfsForArchive(result.restoredFile)
                            fireStateChanged()
                            notify("已成功回滚至备份 ${record.id}", NotificationType.INFORMATION)
                            Messages.showInfoMessage(
                                project,
                                "回滚成功！已恢复原文件：\n${result.restoredFile}",
                                "Class Writer - 回滚成功"
                            )
                        }
                        is RollbackResult.Locked -> {
                            val retry = Messages.showYesNoDialog(
                                project,
                                "目标文件当前被占用，回滚失败：\n${result.reason}\n\n是否重试？",
                                "Class Writer - 文件被占用",
                                "重试回滚",
                                "取消",
                                Messages.getWarningIcon()
                            )
                            if (retry == Messages.YES) rollbackBackup(record)
                        }
                        is RollbackResult.Failed -> {
                            Messages.showErrorDialog(project, "回滚失败：${result.reason}", "Class Writer - 回滚失败")
                        }
                    }
                }
            }
        })
    }

    /**
     * Opens IDEA's native side-by-side Diff comparing decompiled source of [oldBytes] vs [newBytes].
     */
    fun showClassDiff(title: String, oldBytes: ByteArray?, newBytes: ByteArray) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "生成反编译 Diff...", true) {
            override fun run(indicator: ProgressIndicator) {
                val cacheRoot = ClassWriterSettings.getInstance().resolveWorkRootDir()
                val oldText = if (oldBytes != null) {
                    DecompileHelper.decompileBytes(project, oldBytes, cacheRoot)
                } else {
                    "// (原归档中不存在此类，本次为新增类)\n"
                }
                val newText = DecompileHelper.decompileBytes(project, newBytes, cacheRoot)

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    val javaType = FileTypeManager.getInstance().getFileTypeByExtension("java")
                    val factory = DiffContentFactory.getInstance()
                    val left = factory.create(project, oldText, javaType)
                    val right = factory.create(project, newText, javaType)
                    val request = SimpleDiffRequest(
                        title,
                        left,
                        right,
                        "原始 Class（反编译）",
                        "变更后 Class（反编译）"
                    )
                    DiffManager.getInstance().showDiff(project, request)
                }
            }
        })
    }

    fun showWorkspaceSourceDiff(ctx: EditWorkspaceContext) {
        ApplicationManager.getApplication().invokeAndWait {
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        val currentText = try {
            Files.readString(ctx.workspaceFile, StandardCharsets.UTF_8)
        } catch (ex: Exception) {
            notify("读取当前编辑源码失败: ${ex.message}", NotificationType.ERROR)
            return
        }
        val javaType = FileTypeManager.getInstance().getFileTypeByExtension("java")
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(
            "源码变更对比: ${ctx.target.displayPath()}",
            factory.create(project, ctx.decompiledOriginalSource, javaType),
            factory.create(project, currentText, javaType),
            "原始反编译源码",
            "当前编辑源码"
        )
        DiffManager.getInstance().showDiff(project, request)
    }

    /**
     * Repairs both static Fernflower syntax defects (`([[B)`, synthetic bridges) and
     * javac-diagnosed generic type-erasure errors in-place inside an open workspace (single Undo step).
     */
    fun sanitizeWorkspaceInPlace(
        ctx: EditWorkspaceContext,
        compileAndStageAfter: Boolean = false,
        buildImmediatelyAfter: Boolean = false
    ) {
        ApplicationManager.getApplication().invokeAndWait {
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        val currentSource = try {
            Files.readString(ctx.workspaceFile, StandardCharsets.UTF_8)
        } catch (ex: Exception) {
            notify("读取编辑区源码失败: ${ex.message}", NotificationType.ERROR)
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "智能修复反编译与泛型擦除错误: ${ctx.target.displayPath()}",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在执行静态语法清理与 javac 泛型擦除诊断修复..."

                val settings = ClassWriterSettings.getInstance()
                val jdkHome = resolveConfiguredJdkHome(settings)
                val projectCp = collectProjectClasspath()
                val extractor = ClasspathExtractor(settings.resolveWorkRootDir().resolve("classpath-cache"))
                val fullClasspath = extractor.extractClasspath(ctx.target, projectCp)
                val classFqn = ctx.metadata.fqn ?: inferFqnFromTarget(ctx.target)
                val extraArgs = ExternalJavacCompiler.splitCommandArgs(settings.extraJavacArgs)

                val fixResult = sourceFixer.fix(
                    CompileRequest(
                        sourceCode = currentSource,
                        classFqn = classFqn,
                        classpath = fullClasspath,
                        jdkHome = jdkHome,
                        targetJavaVersion = ctx.targetJavaVersion,
                        useReleaseFlag = settings.useReleaseFlag,
                        emitParameters = ctx.metadata.hasMethodParametersAttr,
                        extraJavacArgs = extraArgs
                    )
                )

                val changed = fixResult.fixedSource != currentSource
                if (changed) {
                    ApplicationManager.getApplication().invokeAndWait {
                        if (project.isDisposed) return@invokeAndWait
                        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(ctx.workspaceFile)
                        val document = vFile?.let { FileDocumentManager.getInstance().getDocument(it) }
                        if (document != null) {
                            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(
                                project,
                                "Class Writer 智能修复反编译与泛型擦除语法",
                                null,
                                { document.setText(fixResult.fixedSource) }
                            )
                            FileDocumentManager.getInstance().saveDocument(document)
                        } else {
                            Files.writeString(ctx.workspaceFile, fixResult.fixedSource, StandardCharsets.UTF_8)
                        }
                    }
                }

                when {
                    fixResult.compiledSuccessfully -> {
                        val summary = if (fixResult.fixesApplied.isNotEmpty()) {
                            "智能修复成功：共自动修复 ${fixResult.fixesApplied.size} 处反编译/泛型擦除错误（迭代 ${fixResult.iterationsRun} 轮），已通过 javac 校验（支持 Ctrl+Z 撤销）。"
                        } else {
                            "当前源码已可直接通过 javac 编译，无需修复。"
                        }
                        notify(summary, NotificationType.INFORMATION)
                        if (compileAndStageAfter) {
                            compileWorkspaceAndStage(ctx.workspaceFile, buildImmediately = buildImmediatelyAfter)
                        }
                    }
                    fixResult.fixesApplied.isNotEmpty() -> {
                        notify(
                            "已自动修复 ${fixResult.fixesApplied.size} 处反编译/泛型擦除错误（支持 Ctrl+Z 撤销），仍有 ${fixResult.remainingErrorCount} 处编译错误需手动确认。",
                            NotificationType.WARNING
                        )
                        ApplicationManager.getApplication().invokeLater {
                            if (!project.isDisposed) {
                                CompileErrorDialog(
                                    project = project,
                                    service = this@ClassWriterProjectService,
                                    ctx = ctx,
                                    result = fixResult.finalCompileResult,
                                    buildImmediatelyOnRetry = buildImmediatelyAfter
                                ).show()
                            }
                        }
                    }
                    else -> {
                        notify(
                            "未找到可安全自动修复的泛型擦除或反编译语法错误（剩余 ${fixResult.remainingErrorCount} 处错误）。建议查看报错行或改用「单方法热补丁 (Javassist)」。",
                            NotificationType.WARNING
                        )
                        if (compileAndStageAfter) {
                            ApplicationManager.getApplication().invokeLater {
                                if (!project.isDisposed) {
                                    CompileErrorDialog(
                                        project = project,
                                        service = this@ClassWriterProjectService,
                                        ctx = ctx,
                                        result = fixResult.finalCompileResult,
                                        buildImmediatelyOnRetry = buildImmediatelyAfter
                                    ).show()
                                }
                            }
                        }
                    }
                }
            }
        })
    }

    /**
     * Opens a text/config resource entry (e.g., application.yml, logback.xml, *.properties) inside
     * a JAR or nested JAR in an editable IDEA workspace with native syntax highlighting.
     */
    fun openEditableResource(target: ArchiveTarget) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "读取资源文件: ${target.displayPath()}", true) {
            override fun run(indicator: ProgressIndicator) {
                val bytes = ArchiveInspector.readEntryBytes(target)
                if (bytes == null) {
                    notify("无法读取资源文件: ${target.displayPath()}", NotificationType.ERROR)
                    return
                }
                if (bytes.size > 10 * 1024 * 1024) {
                    notify("资源文件超过 10MB，不建议作为文本编辑: ${target.displayPath()}", NotificationType.WARNING)
                    return
                }
                val looksBinary = bytes.take(4096).any { it == 0.toByte() }
                if (looksBinary) {
                    notify("该资源似乎是二进制文件，已跳过文本编辑: ${target.displayPath()}", NotificationType.WARNING)
                    return
                }

                val text = String(bytes, StandardCharsets.UTF_8)
                val cacheRoot = ClassWriterSettings.getInstance().resolveWorkRootDir()
                val hash = ArchiveUtils.sha256(target.fullDisplayPath().toByteArray()).substring(0, 12)
                val fileName = target.normalizedEntryPath.substringAfterLast('/').ifBlank { "resource.txt" }
                val resFile = cacheRoot.resolve("resource-workspaces").resolve(hash).resolve(fileName)
                    .toAbsolutePath().normalize()

                Files.createDirectories(resFile.parent)
                Files.writeString(resFile, text, StandardCharsets.UTF_8)

                resourceWorkspaces[resFile] = ResourceWorkspaceContext(
                    workspaceFile = resFile,
                    target = target,
                    originalText = text
                )

                val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(resFile) ?: return
                VfsUtil.markDirtyAndRefresh(false, false, false, vFile)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    FileEditorManager.getInstance(project).openFile(vFile, true)
                    EditorNotifications.getInstance(project).updateNotifications(vFile)
                }
            }
        })
    }

    fun saveResourceWorkspaceAndStage(workspaceFile: Path, buildImmediately: Boolean) {
        val normalized = workspaceFile.toAbsolutePath().normalize()
        val ctx = resourceWorkspaces[normalized]
        if (ctx == null) {
            notify("未找到该资源编辑区对应的目标归档信息。", NotificationType.ERROR)
            return
        }
        ApplicationManager.getApplication().invokeAndWait {
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        val bytes = try {
            Files.readAllBytes(normalized)
        } catch (ex: Exception) {
            notify("读取修改后的资源文件失败: ${ex.message}", NotificationType.ERROR)
            return
        }
        val session = getOrCreateSession(ctx.target.outerFile)
        session.put(
            target = ctx.target,
            bytes = bytes,
            sourceDescription = "Edited resource ${normalized.fileName}"
        )
        fireStateChanged()
        notify("资源变更已加入 ${ctx.target.outerFile.fileName} 变更队列。", NotificationType.INFORMATION)
        if (buildImmediately) {
            buildPatchedArchive(ctx.target.outerFile)
        }
    }

    fun showResourceWorkspaceDiff(ctx: ResourceWorkspaceContext) {
        ApplicationManager.getApplication().invokeAndWait {
            FileDocumentManager.getInstance().saveAllDocuments()
        }
        val currentText = try {
            Files.readString(ctx.workspaceFile, StandardCharsets.UTF_8)
        } catch (ex: Exception) {
            notify("读取资源文件失败: ${ex.message}", NotificationType.ERROR)
            return
        }
        val ext = ctx.workspaceFile.fileName.toString().substringAfterLast('.', "txt")
        val fileType = FileTypeManager.getInstance().getFileTypeByExtension(ext)
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(
            "资源变更对比: ${ctx.target.displayPath()}",
            factory.create(project, ctx.originalText, fileType),
            factory.create(project, currentText, fileType),
            "原始资源内容",
            "当前编辑内容"
        )
        DiffManager.getInstance().showDiff(project, request)
    }

    fun showResourceBytesDiff(title: String, entryPath: String, oldBytes: ByteArray?, newBytes: ByteArray) {
        val ext = entryPath.substringAfterLast('.', "txt")
        val fileType = FileTypeManager.getInstance().getFileTypeByExtension(ext)
        val oldText = oldBytes?.let { String(it, StandardCharsets.UTF_8) } ?: ""
        val newText = String(newBytes, StandardCharsets.UTF_8)
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest(title, factory.create(project, oldText, fileType), factory.create(project, newText, fileType), "原始资源内容", "变更后资源内容")
        DiffManager.getInstance().showDiff(project, request)
    }

    fun resolveConfiguredJdkHome(settings: ClassWriterSettings = ClassWriterSettings.getInstance()): Path? {
        if (settings.jdkMode == ClassWriterSettings.JDK_MODE_CUSTOM && settings.customJdkHome.isNotBlank()) {
            return Paths.get(settings.customJdkHome.trim())
        }
        val sdkHome = ApplicationManager.getApplication().runReadAction<String?> {
            ProjectRootManager.getInstance(project).projectSdk?.homePath
        }
        return sdkHome?.let { Paths.get(it) }
    }

    fun collectProjectClasspath(): List<Path> {
        return ApplicationManager.getApplication().runReadAction<List<Path>> {
            val result = LinkedHashSet<Path>()
            val roots = OrderEnumerator.orderEntries(project).recursively().classes().roots
            val jarFs = JarFileSystem.getInstance()
            for (root in roots) {
                val localFile = if (root.fileSystem is JarFileSystem) {
                    jarFs.getLocalByEntry(root)
                } else {
                    root
                }
                if (localFile != null) {
                    try {
                        val p = Paths.get(localFile.path).toAbsolutePath().normalize()
                        if (Files.exists(p)) result.add(p)
                    } catch (_: Exception) {
                    }
                }
            }
            result.toList()
        }
    }

    private fun releaseIdeaArchiveHandles() {
        try {
            ApplicationManager.getApplication().invokeAndWait {
                FileDocumentManager.getInstance().saveAllDocuments()
            }
        } catch (_: Exception) {
        }
        // Best-effort reflective release of IDEA's internal ZipHandler FileAccessorCache (Windows JAR lock relief)
        try {
            val cls = Class.forName("com.intellij.openapi.vfs.impl.ZipHandler")
            val method = cls.getDeclaredMethod("clearFileAccessorCache")
            method.isAccessible = true
            method.invoke(null)
        } catch (_: Throwable) {
            // Safe fallback on IDEA versions where ZipHandler internals differ
        }
    }

    private fun refreshIdeaVfsForArchive(targetFile: Path) {
        val localVFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(targetFile)
        if (localVFile != null) {
            localVFile.refresh(false, false)
            val jarRoot = JarFileSystem.getInstance().getJarRootForLocalFile(localVFile)
            jarRoot?.refresh(false, true)
            VfsUtil.markDirtyAndRefresh(true, true, true, localVFile)
        }
    }

    private fun resolveOutputPath(outerFile: Path, settings: ClassWriterSettings): Path {
        val fileName = outerFile.fileName.toString()
        val dotIdx = fileName.lastIndexOf('.')
        val stem = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
        val ext = if (dotIdx > 0) fileName.substring(dotIdx) else ".jar"
        val stamp = OUTPUT_TIMESTAMP.format(Instant.now())
        val outName = "$stem.patched-$stamp$ext"

        val outDir = if (settings.outputMode == ClassWriterSettings.OUTPUT_MODE_CUSTOM_DIR &&
            settings.customOutputDir.isNotBlank()
        ) {
            Paths.get(settings.customOutputDir.trim())
        } else {
            outerFile.parent ?: Paths.get(".")
        }
        return outDir.resolve(outName).toAbsolutePath().normalize()
    }

    private fun inferExpectedMaxMajorVersion(outerFile: Path, patches: List<ArchivePatchEntry>): Int? {
        val firstChain = patches.firstOrNull()?.normalizedNestedChain ?: emptyList()
        return try {
            ClassMetadataInspector.inferBaselineMajorVersion(outerFile, firstChain)
        } catch (_: Exception) {
            null
        }
    }

    private fun inferFqnFromTarget(target: ArchiveTarget): String {
        if (target.isStandaloneClass) {
            return target.outerFile.fileName.toString().removeSuffix(".class")
        }
        var p = target.normalizedEntryPath.removeSuffix(".class")
        when {
            p.startsWith("BOOT-INF/classes/") -> p = p.removePrefix("BOOT-INF/classes/")
            p.startsWith("WEB-INF/classes/") -> p = p.removePrefix("WEB-INF/classes/")
            p.startsWith("META-INF/versions/") -> {
                val rest = p.removePrefix("META-INF/versions/")
                val slash = rest.indexOf('/')
                if (slash > 0) p = rest.substring(slash + 1)
            }
        }
        return p.replace('/', '.')
    }

    fun notify(content: String, type: NotificationType) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            try {
                NotificationGroupManager.getInstance()
                    .getNotificationGroup("Class Writer Notifications")
                    .createNotification("Class Writer", content, type)
                    .notify(project)
            } catch (_: Exception) {
                // Ignore if notification group unavailable in tests
            }
        }
    }

    override fun dispose() {
        listeners.clear()
        sessions.clear()
        workspaces.clear()
        resourceWorkspaces.clear()
        lastBuiltOutputs.clear()
    }

    companion object {
        val ARCHIVE_TARGET_KEY: Key<ArchiveTarget> = Key.create("classwriter.archiveTarget")
        private val OUTPUT_TIMESTAMP: DateTimeFormatter = DateTimeFormatter
            .ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneId.systemDefault())

        fun getInstance(project: Project): ClassWriterProjectService =
            project.getService(ClassWriterProjectService::class.java)
    }
}

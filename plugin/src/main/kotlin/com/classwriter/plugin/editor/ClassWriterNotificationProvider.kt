package com.classwriter.plugin.editor

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.bytecode.ClassMetadataInspector
import com.classwriter.plugin.service.ClassWriterProjectService
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import java.util.function.Function
import javax.swing.JComponent

/**
 * Adds a sleek action bar at the top of both:
 * 1. Read-only .class editors (inside JARs, standalone .class, or staged from nested JARs)
 * 2. Editable temporary .java workspaces created by Class Writer
 */
class ClassWriterNotificationProvider : EditorNotificationProvider {

    override fun collectNotificationData(
        project: Project,
        file: VirtualFile
    ): Function<in FileEditor, out JComponent?>? {
        val service = ClassWriterProjectService.getInstance(project)

        // Case 1: Active editable .java workspace managed by Class Writer
        val workspaceCtx = service.getWorkspaceContext(file)
        if (workspaceCtx != null) {
            val sessionCount = service.getSession(workspaceCtx.target.outerFile)?.size() ?: 0
            val jdkLabel = service.resolveConfiguredJdkHome()?.fileName?.toString() ?: "默认 JDK"
            val targetVer = workspaceCtx.targetJavaVersion?.let { "Java $it" } ?: "自动"
            return Function { fileEditor ->
                val panel = EditorNotificationPanel(fileEditor, EditorNotificationPanel.Status.Info)
                panel.text = "Class Writer 编辑区 | ${workspaceCtx.target.displayPath()}  [目标:$targetVer | JDK:$jdkLabel]"
                panel.createActionLabel("编译并加入队列") {
                    service.compileWorkspaceAndStage(workspaceCtx.workspaceFile, buildImmediately = false)
                }
                panel.createActionLabel("编译并生成新 JAR") {
                    service.compileWorkspaceAndStage(workspaceCtx.workspaceFile, buildImmediately = true)
                }
                panel.createActionLabel("源码 Diff") {
                    service.showWorkspaceSourceDiff(workspaceCtx)
                }
                panel.createActionLabel("智能修复泛型/语法") {
                    service.sanitizeWorkspaceInPlace(workspaceCtx)
                }
                if (sessionCount > 0) {
                    panel.createActionLabel("队列($sessionCount) → 打包") {
                        service.buildPatchedArchive(workspaceCtx.target.outerFile)
                    }
                }
                panel.createActionLabel("JDK 设置") {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, "Class Writer")
                }
                panel
            }
        }

        // Case 1.5: Active editable text resource workspace managed by Class Writer
        val resourceCtx = service.getResourceWorkspaceContext(file)
        if (resourceCtx != null) {
            val sessionCount = service.getSession(resourceCtx.target.outerFile)?.size() ?: 0
            return Function { fileEditor ->
                val panel = EditorNotificationPanel(fileEditor, EditorNotificationPanel.Status.Info)
                panel.text = "Class Writer 资源编辑区 | ${resourceCtx.target.displayPath()}"
                panel.createActionLabel("保存到变更队列") {
                    service.saveResourceWorkspaceAndStage(resourceCtx.workspaceFile, buildImmediately = false)
                }
                panel.createActionLabel("保存并生成新 JAR") {
                    service.saveResourceWorkspaceAndStage(resourceCtx.workspaceFile, buildImmediately = true)
                }
                panel.createActionLabel("内容 Diff") {
                    service.showResourceWorkspaceDiff(resourceCtx)
                }
                if (sessionCount > 0) {
                    panel.createActionLabel("队列($sessionCount) → 打包") {
                        service.buildPatchedArchive(resourceCtx.target.outerFile)
                    }
                }
                panel
            }
        }

        // Case 2: Any .class file (inside Project JAR, standalone .class, or nested JAR staged view)
        val target = service.resolveArchiveTarget(file) ?: return null
        val bytes = try {
            ArchiveInspector.readEntryBytes(target)
        } catch (_: Exception) {
            null
        }
        val meta = bytes?.let { ClassMetadataInspector.inspect(it) }
        val sessionCount = service.getSession(target.outerFile)?.size() ?: 0
        val lastBuilt = service.getLastBuilt(target.outerFile)

        val statusTag = when {
            meta == null -> ""
            meta.isEncryptedOrNonStandard -> " [非标准字节码 ${meta.magicHex}]"
            else -> " [${meta.javaVersionLabel}]"
        }

        return Function { fileEditor ->
            val status = if (meta?.isEncryptedOrNonStandard == true) {
                EditorNotificationPanel.Status.Warning
            } else {
                EditorNotificationPanel.Status.Info
            }
            val panel = EditorNotificationPanel(fileEditor, status)
            panel.text = "Class Writer | ${target.displayPath()}$statusTag"

            panel.createActionLabel("编辑源码 (javac)") {
                service.openEditableSource(target, file)
            }
            if (meta?.isValidClassFile == true) {
                panel.createActionLabel("单方法补丁 (混淆兜底)") {
                    service.openMethodPatchDialog(target)
                }
            }
            panel.createActionLabel("直接替换 .class") {
                service.openImportClassDialog(target.outerFile, target)
            }
            if (sessionCount > 0) {
                panel.createActionLabel("打包队列($sessionCount)") {
                    service.buildPatchedArchive(target.outerFile)
                }
            }
            if (lastBuilt != null && lastBuilt.verificationReport.passed) {
                panel.createActionLabel("一键替换原 JAR") {
                    service.replaceOriginalArchive(lastBuilt)
                }
            }
            panel.createActionLabel("打开面板") {
                ToolWindowManager.getInstance(project).getToolWindow("Class Writer")?.show()
            }
            panel
        }
    }
}

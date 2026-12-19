package com.classwriter.plugin.actions

import com.classwriter.plugin.service.ClassWriterProjectService
import com.classwriter.plugin.ui.ClassWriterToolWindowPanel
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.vfs.JarFileSystem
import com.intellij.openapi.wm.ToolWindowManager
import java.nio.file.Paths

/**
 * Right-click action in Project View / External Libraries to open any JAR/WAR/ZIP in the
 * Class Writer Nested JAR Browser or directly edit/replace a .class file.
 */
class OpenInClassWriterAction : AnAction("在 Class Writer 中打开 / 修改") {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val ext = file?.extension?.lowercase()
        val isSupported = ext in setOf("jar", "war", "ear", "zip", "class")
        e.presentation.isEnabledAndVisible = e.project != null && isSupported
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val service = ClassWriterProjectService.getInstance(project)

        if (file.extension.equals("class", ignoreCase = true)) {
            val target = service.resolveArchiveTarget(file)
            if (target != null) {
                service.openEditableSource(target, file)
                return
            }
        }

        val localFile = if (file.fileSystem is JarFileSystem) {
            JarFileSystem.getInstance().getLocalByEntry(file) ?: file
        } else {
            file
        }
        val path = Paths.get(localFile.path).toAbsolutePath().normalize()
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Class Writer")
        toolWindow?.show {
            val content = toolWindow.contentManager.getContent(0)
            val panel = content?.component as? ClassWriterToolWindowPanel
            panel?.loadArchive(path)
        }
    }
}

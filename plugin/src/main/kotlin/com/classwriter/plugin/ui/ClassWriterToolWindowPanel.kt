package com.classwriter.plugin.ui

import com.classwriter.core.archive.ArchiveEntrySummary
import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.archive.ArchiveLayerInfo
import com.classwriter.core.model.ArchivePatchEntry
import com.classwriter.core.model.ArchiveTarget
import com.classwriter.core.model.PatchOperationType
import com.classwriter.core.replace.BackupRecord
import com.classwriter.plugin.service.ClassWriterProjectService
import com.intellij.icons.AllIcons
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.ui.treeStructure.Tree
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JButton
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTree
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.table.AbstractTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class ClassWriterToolWindowPanel(
    private val project: Project
) : JPanel(BorderLayout()), Disposable {

    private val service = ClassWriterProjectService.getInstance(project)
    private val changeListener: () -> Unit = {
        refreshPatchQueueTable()
        refreshBackupTable()
    }

    // ---- Tab 1: Nested JAR Browser state ----
    private var currentArchivePath: Path? = null
    private val archiveInfoLabel = JBLabel("尚未加载 JAR / WAR / CLASS，请点击「打开本地归档」或右键项目依赖 JAR")
    private val searchField = JBTextField(22).apply {
        emptyText.text = "输入类全限定名跨嵌套 JAR 搜索，如 com.example.Foo"
    }
    private val rootNode = DefaultMutableTreeNode("未加载")
    private val treeModel = DefaultTreeModel(rootNode)
    private val archiveTree = Tree(treeModel)

    // ---- Tab 2: Patch Queue state ----
    private data class QueueRow(
        val outerFile: Path,
        val patch: ArchivePatchEntry
    )
    private val queueRows = mutableListOf<QueueRow>()
    private val queueTableModel = QueueTableModel()
    private val queueTable = JBTable(queueTableModel)

    // ---- Tab 3: Backups state ----
    private val backupRows = mutableListOf<BackupRecord>()
    private val backupTableModel = BackupTableModel()
    private val backupTable = JBTable(backupTableModel)

    init {
        val tabs = JBTabbedPane()
        tabs.addTab("嵌套 JAR 浏览器", buildBrowserTab())
        tabs.addTab("变更队列 & 打包", buildPatchQueueTab())
        tabs.addTab("备份与回滚", buildBackupTab())
        add(tabs, BorderLayout.CENTER)

        service.addChangeListener(changeListener)
        refreshPatchQueueTable()
        refreshBackupTable()
    }

    private fun buildBrowserTab(): JPanel {
        val panel = JPanel(BorderLayout(0, 6))

        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
        val openBtn = JButton("打开本地 JAR/WAR/CLASS").apply {
            addActionListener { chooseAndLoadArchive() }
        }
        val fromEditorBtn = JButton("定位当前编辑器").apply {
            addActionListener { loadFromCurrentEditor() }
        }
        val importBtn = JButton("导入 .class 匹配替换").apply {
            addActionListener {
                val path = currentArchivePath
                if (path == null) {
                    Messages.showInfoMessage(project, "请先打开目标 JAR / WAR / CLASS。", "Class Writer")
                } else {
                    service.openImportClassDialog(path)
                }
            }
        }
        val searchBtn = JButton("跨嵌套搜索类").apply {
            addActionListener { searchClassAcrossNested() }
        }
        searchField.addActionListener { searchClassAcrossNested() }

        toolbar.add(openBtn)
        toolbar.add(fromEditorBtn)
        toolbar.add(importBtn)
        toolbar.add(searchField)
        toolbar.add(searchBtn)

        val header = JPanel(BorderLayout(0, 2))
        header.add(toolbar, BorderLayout.NORTH)
        header.add(archiveInfoLabel, BorderLayout.SOUTH)
        panel.add(header, BorderLayout.NORTH)

        archiveTree.isRootVisible = true
        archiveTree.showsRootHandles = true
        archiveTree.cellRenderer = ArchiveTreeRenderer()

        archiveTree.addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillExpand(event: TreeExpansionEvent) {
                val node = event.path.lastPathComponent as? DefaultMutableTreeNode ?: return
                val data = node.userObject as? ArchiveNodeData ?: return
                if (data.kind == NodeKind.NESTED_ARCHIVE && !data.childrenLoaded) {
                    loadNestedArchiveChildren(node, data)
                }
            }

            override fun treeWillCollapse(event: TreeExpansionEvent) {}
        })

        archiveTree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    val data = selectedNodeData() ?: return
                    val target = data.target ?: return
                    when (data.kind) {
                        NodeKind.CLASS_ENTRY -> service.openNestedClassInEditor(target)
                        NodeKind.RESOURCE_ENTRY -> {
                            if (isLikelyEditableTextResource(data.label)) {
                                service.openEditableResource(target)
                            }
                        }
                        else -> {}
                    }
                }
            }

            override fun mousePressed(e: MouseEvent) {
                if (e.isPopupTrigger) showContextMenu(e)
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger) showContextMenu(e)
            }
        })

        panel.add(JBScrollPane(archiveTree), BorderLayout.CENTER)
        return panel
    }

    private fun buildPatchQueueTab(): JPanel {
        val panel = JPanel(BorderLayout(0, 6))

        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
        val diffBtn = JButton("查看选中项 Diff").apply {
            addActionListener { showSelectedQueueDiff() }
        }
        val removeBtn = JButton("移除选中项").apply {
            addActionListener { removeSelectedQueueItem() }
        }
        val clearBtn = JButton("清空当前目标队列").apply {
            addActionListener { clearSelectedSession() }
        }
        val buildBtn = JButton("无损打包生成新 JAR 并校验").apply {
            addActionListener {
                val outer = selectedQueueOuterFile() ?: return@addActionListener
                service.buildPatchedArchive(outer)
            }
        }
        val replaceBtn = JButton("一键替换原 JAR（使用最近校验通过产物）").apply {
            addActionListener {
                val outer = selectedQueueOuterFile() ?: currentArchivePath
                if (outer == null) {
                    Messages.showInfoMessage(project, "请先选择一个目标归档。", "Class Writer")
                    return@addActionListener
                }
                val lastBuilt = service.getLastBuilt(outer)
                if (lastBuilt == null) {
                    Messages.showInfoMessage(project, "尚未为 ${outer.fileName} 生成新 JAR，请先点击「无损打包生成新 JAR 并校验」。", "Class Writer")
                } else {
                    service.replaceOriginalArchive(lastBuilt)
                }
            }
        }

        toolbar.add(diffBtn)
        toolbar.add(removeBtn)
        toolbar.add(clearBtn)
        toolbar.add(buildBtn)
        toolbar.add(replaceBtn)
        panel.add(toolbar, BorderLayout.NORTH)

        queueTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        panel.add(JBScrollPane(queueTable), BorderLayout.CENTER)
        return panel
    }

    private fun buildBackupTab(): JPanel {
        val panel = JPanel(BorderLayout(0, 6))

        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
        val rollbackBtn = JButton("一键回滚到此备份").apply {
            addActionListener {
                val rec = selectedBackupRecord() ?: return@addActionListener
                service.rollbackBackup(rec)
            }
        }
        val revealBtn = JButton("打开备份所在目录").apply {
            addActionListener {
                val rec = selectedBackupRecord() ?: return@addActionListener
                val p = Paths.get(rec.backupPath)
                if (Files.exists(p)) {
                    RevealFileAction.openFile(p)
                } else {
                    Messages.showWarningDialog(project, "备份文件已不存在：$p", "Class Writer")
                }
            }
        }
        val deleteBtn = JButton("删除选中备份").apply {
            addActionListener {
                val rec = selectedBackupRecord() ?: return@addActionListener
                val ans = Messages.showYesNoDialog(
                    project,
                    "确认删除备份 ${rec.id}？删除后无法回滚到该版本。",
                    "Class Writer - 删除备份",
                    Messages.getWarningIcon()
                )
                if (ans == Messages.YES) {
                    service.getBackupManager().deleteBackup(rec.id)
                    refreshBackupTable()
                }
            }
        }
        val refreshBtn = JButton("刷新").apply {
            addActionListener { refreshBackupTable() }
        }

        toolbar.add(rollbackBtn)
        toolbar.add(revealBtn)
        toolbar.add(deleteBtn)
        toolbar.add(refreshBtn)
        panel.add(toolbar, BorderLayout.NORTH)

        backupTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        panel.add(JBScrollPane(backupTable), BorderLayout.CENTER)
        return panel
    }

    fun loadArchive(path: Path) {
        val normalized = path.toAbsolutePath().normalize()
        if (!Files.isRegularFile(normalized)) {
            Messages.showErrorDialog(project, "文件不存在：$normalized", "Class Writer")
            return
        }
        currentArchivePath = normalized

        if (normalized.fileName.toString().endsWith(".class", ignoreCase = true)) {
            val target = ArchiveTarget(normalized)
            rootNode.removeAllChildren()
            rootNode.userObject = ArchiveNodeData(
                label = normalized.fileName.toString(),
                kind = NodeKind.CLASS_ENTRY,
                target = target,
                nestedChain = emptyList(),
                childrenLoaded = true
            )
            treeModel.reload()
            archiveInfoLabel.text = "独立 Class 文件：$normalized"
            return
        }

        archiveInfoLabel.text = "正在加载归档：$normalized ..."
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "加载归档 ${normalized.fileName}", true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val layerInfo: ArchiveLayerInfo = ArchiveInspector.inspectLayer(normalized)
                    val entries: List<ArchiveEntrySummary> = ArchiveInspector.listEntries(normalized)

                    ApplicationManager.getApplication().invokeLater {
                        if (project.isDisposed) return@invokeLater
                        val tags = buildList {
                            add("${layerInfo.entryCount} 条目")
                            if (layerInfo.startClass != null) add("SpringBoot: ${layerInfo.startClass}")
                            else if (layerInfo.mainClass != null) add("Main: ${layerInfo.mainClass}")
                            if (layerInfo.preambleLength > 0) add("含可执行脚本(${layerInfo.preambleLength}B)")
                            if (layerInfo.signatureFiles.isNotEmpty()) add("⚠ 已签名(${layerInfo.signatureFiles.size})")
                            if (layerInfo.multiRelease) add("Multi-Release")
                        }
                        archiveInfoLabel.text = "$normalized  [${tags.joinToString(" | ")}]"

                        rootNode.removeAllChildren()
                        rootNode.userObject = ArchiveNodeData(
                            label = normalized.fileName.toString(),
                            kind = NodeKind.ROOT_ARCHIVE,
                            target = ArchiveTarget(normalized),
                            nestedChain = emptyList(),
                            childrenLoaded = true
                        )
                        populateEntriesIntoNode(rootNode, normalized, emptyList(), entries)
                        treeModel.reload()
                        archiveTree.expandRow(0)
                    }
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        archiveInfoLabel.text = "加载失败：${ex.message}"
                        Messages.showErrorDialog(project, "读取归档失败：${ex.message}", "Class Writer")
                    }
                }
            }
        })
    }

    private fun loadNestedArchiveChildren(parentNode: DefaultMutableTreeNode, data: ArchiveNodeData) {
        val outer = currentArchivePath ?: return
        data.childrenLoaded = true
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "展开嵌套归档 ${data.label}", true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val entries = ArchiveInspector.listEntries(outer, data.nestedChain)
                    ApplicationManager.getApplication().invokeLater {
                        if (project.isDisposed) return@invokeLater
                        parentNode.removeAllChildren()
                        populateEntriesIntoNode(parentNode, outer, data.nestedChain, entries)
                        treeModel.nodeStructureChanged(parentNode)
                        archiveTree.expandPath(TreePath(parentNode.path))
                    }
                } catch (ex: Exception) {
                    data.childrenLoaded = false
                    ApplicationManager.getApplication().invokeLater {
                        parentNode.removeAllChildren()
                        parentNode.add(DefaultMutableTreeNode("加载失败: ${ex.message}"))
                        treeModel.nodeStructureChanged(parentNode)
                    }
                }
            }
        })
    }

    private fun populateEntriesIntoNode(
        parentNode: DefaultMutableTreeNode,
        outerFile: Path,
        nestedChain: List<String>,
        entries: List<ArchiveEntrySummary>
    ) {
        val dirNodes = HashMap<String, DefaultMutableTreeNode>()

        fun getOrCreateDir(dirPath: String): DefaultMutableTreeNode {
            dirNodes[dirPath]?.let { return it }
            val trimmed = dirPath.removeSuffix("/")
            val slash = trimmed.lastIndexOf('/')
            val parent = if (slash > 0) getOrCreateDir(trimmed.substring(0, slash + 1)) else parentNode
            val name = if (slash >= 0) trimmed.substring(slash + 1) else trimmed
            val node = DefaultMutableTreeNode(
                ArchiveNodeData(
                    label = name,
                    kind = NodeKind.DIRECTORY,
                    target = null,
                    nestedChain = nestedChain,
                    childrenLoaded = true
                )
            )
            parent.add(node)
            dirNodes[dirPath] = node
            return node
        }

        val sorted = entries.filter { !it.isDirectory }.sortedWith(
            compareBy<ArchiveEntrySummary>({ !it.isNestedArchive }, { it.name })
        )

        for (entry in sorted) {
            val slash = entry.name.lastIndexOf('/')
            val container = if (slash > 0) getOrCreateDir(entry.name.substring(0, slash + 1)) else parentNode
            val leafName = if (slash >= 0) entry.name.substring(slash + 1) else entry.name

            when {
                entry.isNestedArchive -> {
                    val storedTag = if (entry.isStored) "STORED" else "DEFLATED"
                    val childChain = nestedChain + entry.name
                    val node = DefaultMutableTreeNode(
                        ArchiveNodeData(
                            label = leafName,
                            extraInfo = "[$storedTag, ${formatSize(entry.size)}]",
                            kind = NodeKind.NESTED_ARCHIVE,
                            target = ArchiveTarget(outerFile, childChain, ""),
                            nestedChain = childChain,
                            childrenLoaded = false
                        )
                    )
                    node.add(DefaultMutableTreeNode("展开加载嵌套归档..."))
                    container.add(node)
                }
                entry.name.endsWith(".class", ignoreCase = true) -> {
                    val node = DefaultMutableTreeNode(
                        ArchiveNodeData(
                            label = leafName,
                            extraInfo = formatSize(entry.size),
                            kind = NodeKind.CLASS_ENTRY,
                            target = ArchiveTarget(outerFile, nestedChain, entry.name),
                            nestedChain = nestedChain,
                            childrenLoaded = true
                        )
                    )
                    container.add(node)
                }
                else -> {
                    val node = DefaultMutableTreeNode(
                        ArchiveNodeData(
                            label = leafName,
                            extraInfo = formatSize(entry.size),
                            kind = NodeKind.RESOURCE_ENTRY,
                            target = ArchiveTarget(outerFile, nestedChain, entry.name),
                            nestedChain = nestedChain,
                            childrenLoaded = true
                        )
                    )
                    container.add(node)
                }
            }
        }
    }

    private fun chooseAndLoadArchive() {
        val descriptor = FileChooserDescriptor(true, false, true, true, false, false)
            .withTitle("选择 JAR / WAR / EAR / ZIP / CLASS 文件")
            .withFileFilter {
                val ext = it.extension?.lowercase()
                ext in setOf("jar", "war", "ear", "zip", "class")
            }
        val file = FileChooser.chooseFile(descriptor, project, null) ?: return
        loadArchive(Paths.get(file.path))
    }

    private fun loadFromCurrentEditor() {
        val vFile = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        if (vFile == null) {
            Messages.showInfoMessage(project, "当前没有打开的编辑器文件。", "Class Writer")
            return
        }
        val target = service.resolveArchiveTarget(vFile)
            ?: service.getWorkspaceContext(vFile)?.target
        if (target == null) {
            Messages.showInfoMessage(project, "当前编辑器文件不是 JAR 中的 .class 或 Class Writer 编辑工作区。", "Class Writer")
            return
        }
        loadArchive(target.outerFile)
    }

    private fun searchClassAcrossNested() {
        val outer = currentArchivePath
        if (outer == null) {
            Messages.showInfoMessage(project, "请先打开一个 JAR / WAR 归档。", "Class Writer")
            return
        }
        val raw = searchField.text.trim()
        if (raw.isEmpty()) return
        val normalizedInternal = raw.removeSuffix(".class").replace('.', '/')

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "跨嵌套归档搜索: $raw", true) {
            override fun run(indicator: ProgressIndicator) {
                val matches = ArchiveInspector.findClassLocations(outer, normalizedInternal)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    if (matches.isEmpty()) {
                        Messages.showInfoMessage(
                            project,
                            "未在 ${outer.fileName} 及其嵌套 JAR 中找到类：$raw\n（请输入完整类名，如 com.example.OrderService）",
                            "Class Writer - 搜索结果"
                        )
                        return@invokeLater
                    }
                    if (matches.size == 1) {
                        service.openNestedClassInEditor(matches.first())
                    } else {
                        val displayToTarget = matches.associateBy { it.displayPath() }
                        JBPopupFactory.getInstance()
                            .createPopupChooserBuilder(displayToTarget.keys.toList())
                            .setTitle("在多个位置找到 $raw (${matches.size})，请选择打开")
                            .setItemChosenCallback { chosen ->
                                displayToTarget[chosen]?.let { service.openNestedClassInEditor(it) }
                            }
                            .createPopup()
                            .showCenteredInCurrentWindow(project)
                    }
                }
            }
        })
    }

    private fun showContextMenu(e: MouseEvent) {
        val path = archiveTree.getPathForLocation(e.x, e.y) ?: return
        archiveTree.selectionPath = path
        val data = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? ArchiveNodeData ?: return
        val target = data.target ?: return

        val popup = JPopupMenu()
        when (data.kind) {
            NodeKind.CLASS_ENTRY -> {
                popup.add(JMenuItem("打开反编译视图").apply {
                    addActionListener { service.openNestedClassInEditor(target) }
                })
                popup.add(JMenuItem("编辑源码 (javac)").apply {
                    addActionListener { service.openEditableSource(target) }
                })
                popup.add(JMenuItem("单方法热补丁 (Javassist 混淆兜底)").apply {
                    addActionListener { service.openMethodPatchDialog(target) }
                })
                popup.add(JMenuItem("导入外部 .class 替换").apply {
                    addActionListener { service.openImportClassDialog(target.outerFile, target) }
                })
                popup.addSeparator()
                popup.add(JMenuItem("标记删除此 Entry").apply {
                    addActionListener {
                        val session = service.getOrCreateSession(target.outerFile)
                        session.delete(target.normalizedNestedChain, target.normalizedEntryPath, "Manual delete from browser")
                        service.fireStateChanged()
                    }
                })
            }
            NodeKind.RESOURCE_ENTRY -> {
                popup.add(JMenuItem("编辑文本资源 (YAML/XML/Properties 等)").apply {
                    addActionListener { service.openEditableResource(target) }
                })
                popup.addSeparator()
                popup.add(JMenuItem("标记删除此 Entry").apply {
                    addActionListener {
                        val session = service.getOrCreateSession(target.outerFile)
                        session.delete(target.normalizedNestedChain, target.normalizedEntryPath, "Manual delete from browser")
                        service.fireStateChanged()
                    }
                })
            }
            NodeKind.NESTED_ARCHIVE, NodeKind.ROOT_ARCHIVE -> {
                popup.add(JMenuItem("导入外部 .class 到此归档").apply {
                    addActionListener { service.openImportClassDialog(target.outerFile, target) }
                })
                popup.add(JMenuItem("立即打包当前队列").apply {
                    addActionListener { service.buildPatchedArchive(target.outerFile) }
                })
            }
            else -> return
        }
        popup.show(archiveTree, e.x, e.y)
    }

    private fun selectedNodeData(): ArchiveNodeData? {
        val node = archiveTree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return null
        return node.userObject as? ArchiveNodeData
    }

    private fun refreshPatchQueueTable() {
        queueRows.clear()
        for (session in service.getAllSessions()) {
            for (patch in session.listPatches()) {
                queueRows.add(QueueRow(session.outerFile, patch))
            }
        }
        queueTableModel.fireTableDataChanged()
    }

    private fun refreshBackupTable() {
        backupRows.clear()
        backupRows.addAll(service.getBackupManager().listBackups())
        backupTableModel.fireTableDataChanged()
    }

    private fun selectedQueueOuterFile(): Path? {
        val idx = queueTable.selectedRow
        if (idx in queueRows.indices) return queueRows[idx].outerFile
        val first = queueRows.firstOrNull()?.outerFile
        if (first != null) return first
        Messages.showInfoMessage(project, "变更队列为空。", "Class Writer")
        return null
    }

    private fun showSelectedQueueDiff() {
        val idx = queueTable.selectedRow
        if (idx !in queueRows.indices) {
            Messages.showInfoMessage(project, "请先在变更队列中选中一条记录。", "Class Writer")
            return
        }
        val row = queueRows[idx]
        if (row.patch.operation == PatchOperationType.DELETE || row.patch.bytes == null) {
            Messages.showInfoMessage(project, "该条目为删除操作，无新字节码可对比。", "Class Writer")
            return
        }
        val target = ArchiveTarget(row.outerFile, row.patch.normalizedNestedChain, row.patch.normalizedEntryPath)
        val oldBytes = try {
            ArchiveInspector.readEntryBytes(target)
        } catch (_: Exception) {
            null
        }
        val newBytes = row.patch.bytes!!
        if (target.normalizedEntryPath.endsWith(".class", ignoreCase = true) || target.isStandaloneClass) {
            service.showClassDiff("变更队列 Diff: ${target.displayPath()}", oldBytes, newBytes)
        } else {
            service.showResourceBytesDiff("变更队列资源 Diff: ${target.displayPath()}", target.normalizedEntryPath, oldBytes, newBytes)
        }
    }

    private fun removeSelectedQueueItem() {
        val idx = queueTable.selectedRow
        if (idx !in queueRows.indices) return
        val row = queueRows[idx]
        service.getSession(row.outerFile)?.removePatch(row.patch.targetKey())
        service.fireStateChanged()
    }

    private fun clearSelectedSession() {
        val outer = selectedQueueOuterFile() ?: return
        val ans = Messages.showYesNoDialog(
            project,
            "确认清空 ${outer.fileName} 的所有待打包变更？",
            "Class Writer - 清空队列",
            Messages.getQuestionIcon()
        )
        if (ans == Messages.YES) {
            service.getSession(outer)?.clear()
            service.fireStateChanged()
        }
    }

    private fun selectedBackupRecord(): BackupRecord? {
        val idx = backupTable.selectedRow
        if (idx !in backupRows.indices) {
            Messages.showInfoMessage(project, "请先选中一条备份记录。", "Class Writer")
            return null
        }
        return backupRows[idx]
    }

    private fun isLikelyEditableTextResource(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in setOf(
            "yml", "yaml", "properties", "xml", "json", "txt", "conf", "cfg",
            "ini", "sql", "factories", "imports", "mf", "md", "sh", "bat", "toml", "csv"
        )
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 0 -> ""
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "${bytes / 1024}KB"
        else -> String.format("%.1fMB", bytes / (1024.0 * 1024.0))
    }

    override fun dispose() {
        service.removeChangeListener(changeListener)
    }

    private enum class NodeKind {
        ROOT_ARCHIVE,
        DIRECTORY,
        NESTED_ARCHIVE,
        CLASS_ENTRY,
        RESOURCE_ENTRY
    }

    private data class ArchiveNodeData(
        val label: String,
        val extraInfo: String = "",
        val kind: NodeKind,
        val target: ArchiveTarget?,
        val nestedChain: List<String>,
        var childrenLoaded: Boolean
    )

    private class ArchiveTreeRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean
        ) {
            val node = value as? DefaultMutableTreeNode ?: return
            val data = node.userObject as? ArchiveNodeData
            if (data == null) {
                append(node.userObject?.toString() ?: "")
                return
            }
            icon = when (data.kind) {
                NodeKind.ROOT_ARCHIVE, NodeKind.NESTED_ARCHIVE -> AllIcons.FileTypes.Archive
                NodeKind.DIRECTORY -> AllIcons.Nodes.Folder
                NodeKind.CLASS_ENTRY -> AllIcons.Nodes.Class
                NodeKind.RESOURCE_ENTRY -> AllIcons.FileTypes.Any_type
            }
            append(data.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
            if (data.extraInfo.isNotEmpty()) {
                append("  ${data.extraInfo}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
    }

    private inner class QueueTableModel : AbstractTableModel() {
        private val cols = arrayOf("外层归档", "操作", "目标路径（含嵌套层级）", "大小", "来源")
        override fun getRowCount(): Int = queueRows.size
        override fun getColumnCount(): Int = cols.size
        override fun getColumnName(column: Int): String = cols[column]
        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val r = queueRows[rowIndex]
            return when (columnIndex) {
                0 -> r.outerFile.fileName.toString()
                1 -> r.patch.operation.name
                2 -> r.patch.targetKey().ifEmpty { r.outerFile.fileName.toString() }
                3 -> r.patch.bytes?.size?.let { formatSize(it.toLong()) } ?: "-"
                4 -> r.patch.sourceDescription
                else -> ""
            }
        }
    }

    private inner class BackupTableModel : AbstractTableModel() {
        private val cols = arrayOf("备份时间", "目标原文件", "变更项数", "原 SHA-256", "备注")
        override fun getRowCount(): Int = backupRows.size
        override fun getColumnCount(): Int = cols.size
        override fun getColumnName(column: Int): String = cols[column]
        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val b = backupRows[rowIndex]
            return when (columnIndex) {
                0 -> TIME_FMT.format(Instant.ofEpochMilli(b.timestampEpochMs))
                1 -> b.originalPath
                2 -> b.modifiedEntries.size
                3 -> b.originalSha256.take(16)
                4 -> b.note
                else -> ""
            }
        }
    }

    companion object {
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault())
    }
}

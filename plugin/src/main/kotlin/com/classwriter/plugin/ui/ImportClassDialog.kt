package com.classwriter.plugin.ui

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.bytecode.ClassMetadataInspector
import com.classwriter.core.model.ArchiveTarget
import com.classwriter.core.patch.ClassImportItem
import com.classwriter.core.patch.ClassImportMatcher
import com.classwriter.plugin.service.ClassWriterProjectService
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.ActionEvent
import java.nio.file.Path
import java.nio.file.Paths
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel

/**
 * Entry A dialog: select one or more externally supplied .class files (e.g., vendor hotfixes),
 * auto-match them across standalone or nested JARs, inspect decompiled Diff, and stage or build immediately.
 */
class ImportClassDialog(
    private val project: Project,
    private val service: ClassWriterProjectService,
    private val outerFile: Path,
    private val preferredTarget: ArchiveTarget?
) : DialogWrapper(project) {

    private data class RowState(
        val item: ClassImportItem,
        var chosenTarget: ArchiveTarget?
    )

    private val rows = mutableListOf<RowState>()
    private val tableModel = ImportTableModel()
    private val table = JBTable(tableModel)
    private val targetOverrideCombo = ComboBox<String>()
    private var updatingCombo = false

    init {
        title = "Class Writer - 直接导入外部 .class 文件 (${outerFile.fileName})"
        init()
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, 8)).apply {
            preferredSize = Dimension(880, 440)
        }

        val topBar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 2))
        val pickBtn = JButton("选择外部 .class 文件（支持多选）").apply {
            addActionListener { chooseClassFiles() }
        }
        val diffBtn = JButton("对比选中项反编译 Diff").apply {
            addActionListener { showSelectedDiff() }
        }
        val removeBtn = JButton("移除选中项").apply {
            addActionListener {
                val idx = table.selectedRow
                if (idx in rows.indices) {
                    rows.removeAt(idx)
                    tableModel.fireTableDataChanged()
                }
            }
        }
        topBar.add(pickBtn)
        topBar.add(diffBtn)
        topBar.add(removeBtn)
        root.add(topBar, BorderLayout.NORTH)

        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.autoResizeMode = JBTable.AUTO_RESIZE_LAST_COLUMN
        table.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting) syncTargetSelector()
        }
        root.add(JBScrollPane(table), BorderLayout.CENTER)

        val bottomBar = JPanel(BorderLayout(8, 0))
        bottomBar.add(JBLabel("当存在多个匹配（如 Multi-Release 或多嵌套 JAR）时可切换选中项的目标位置:"), BorderLayout.WEST)
        targetOverrideCombo.addActionListener {
            if (updatingCombo) return@addActionListener
            val rowIdx = table.selectedRow
            val selIdx = targetOverrideCombo.selectedIndex
            if (rowIdx in rows.indices && selIdx >= 0) {
                val r = rows[rowIdx]
                if (selIdx < r.item.matchedTargets.size) {
                    r.chosenTarget = r.item.matchedTargets[selIdx]
                    tableModel.fireTableRowsUpdated(rowIdx, rowIdx)
                }
            }
        }
        bottomBar.add(targetOverrideCombo, BorderLayout.CENTER)
        root.add(bottomBar, BorderLayout.SOUTH)

        return root
    }

    private fun chooseClassFiles() {
        val descriptor = FileChooserDescriptor(true, false, false, false, false, true)
            .withTitle("选择待导入的 .class 文件")
            .withDescription("支持同时选择主类及关联内部类（如 Foo.class 和 Foo$1.class），插件将自动在目标及嵌套 JAR 中精准定位")
            .withFileFilter { it.extension.equals("class", ignoreCase = true) }

        val chosen = FileChooser.chooseFiles(descriptor, project, null)
        if (chosen.isEmpty()) return

        val paths = chosen.map { Paths.get(it.path).toAbsolutePath().normalize() }
        val preferredChain = preferredTarget?.normalizedNestedChain
        val preferredPrefix = if (preferredTarget != null && !preferredTarget.isStandaloneClass) {
            val origBytes = try {
                ArchiveInspector.readEntryBytes(preferredTarget)
            } catch (_: Exception) {
                null
            }
            val origInternal = origBytes?.let { ClassMetadataInspector.inspect(it).internalName }
            if (origInternal != null) {
                ClassMetadataInspector.extractEntryPrefix(preferredTarget.normalizedEntryPath, origInternal)
            } else {
                null
            }
        } else {
            null
        }

        var matchedItems: List<ClassImportItem> = emptyList()
        val completed = ProgressManager.getInstance().runProcessWithProgressSynchronously(
            {
                matchedItems = ClassImportMatcher.matchClassFiles(
                    outerArchive = outerFile,
                    classFiles = paths,
                    preferredNestedChain = preferredChain,
                    preferredEntryPrefix = preferredPrefix
                )
            },
            "正在扫描目标归档并自动匹配 .class 路径...",
            true,
            project
        )
        if (!completed) return

        for (item in matchedItems) {
            // If user opened this dialog directly from a specific target .class and selected 1 single class file
            // whose class name matches (or standalone .class), prefer preferredTarget
            val defaultTarget = if (preferredTarget != null && preferredTarget.isStandaloneClass && paths.size == 1) {
                preferredTarget
            } else {
                item.selectedTarget
            }
            rows.add(RowState(item, defaultTarget))
        }
        tableModel.fireTableDataChanged()
        if (rows.isNotEmpty() && table.selectedRow < 0) {
            table.setRowSelectionInterval(0, 0)
        }
        syncTargetSelector()
    }

    private fun syncTargetSelector() {
        updatingCombo = true
        try {
            targetOverrideCombo.removeAllItems()
            val idx = table.selectedRow
            if (idx !in rows.indices) {
                targetOverrideCombo.isEnabled = false
                return
            }
            val row = rows[idx]
            if (row.item.matchedTargets.size > 1) {
                for (t in row.item.matchedTargets) {
                    targetOverrideCombo.addItem(t.displayPath())
                }
                val selectedIdx = row.item.matchedTargets.indexOf(row.chosenTarget).coerceAtLeast(0)
                targetOverrideCombo.selectedIndex = selectedIdx
                targetOverrideCombo.isEnabled = true
            } else {
                targetOverrideCombo.addItem(row.chosenTarget?.displayPath() ?: "无法确定目标路径")
                targetOverrideCombo.isEnabled = false
            }
        } finally {
            updatingCombo = false
        }
    }

    private fun showSelectedDiff() {
        val idx = table.selectedRow
        if (idx !in rows.indices) {
            Messages.showInfoMessage(project, "请先在列表中选中一个 .class 文件。", "Class Writer")
            return
        }
        val row = rows[idx]
        val target = row.chosenTarget
        val oldBytes = if (target != null && !row.item.isNewEntry) {
            try {
                ArchiveInspector.readEntryBytes(target)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        service.showClassDiff(
            title = "外部 .class 替换 Diff: ${row.item.metadata.fqn ?: row.item.sourceFile.fileName}",
            oldBytes = oldBytes,
            newBytes = row.item.bytes
        )
    }

    private fun stageAll(buildImmediately: Boolean) {
        val validRows = rows.filter { it.item.metadata.isValidClassFile && it.chosenTarget != null }
        if (validRows.isEmpty()) {
            Messages.showWarningDialog(project, "请先选择至少一个有效的 .class 文件。", "Class Writer")
            return
        }

        val warnings = validRows.mapNotNull { it.item.versionWarning }
        if (warnings.isNotEmpty()) {
            val proceed = Messages.showYesNoDialog(
                project,
                "检测到字节码版本兼容性提示：\n\n${warnings.joinToString("\n")}\n\n确认继续加入变更队列？",
                "Class Writer - 字节码版本提示",
                "继续",
                "取消",
                Messages.getWarningIcon()
            )
            if (proceed != Messages.YES) return
        }

        val session = service.getOrCreateSession(outerFile)
        for (row in validRows) {
            val target = row.chosenTarget!!
            session.put(
                target = target,
                bytes = row.item.bytes,
                sourceDescription = "Imported ${row.item.sourceFile.fileName}"
            )
        }
        service.fireStateChanged()
        close(OK_EXIT_CODE)
        if (buildImmediately) {
            service.buildPatchedArchive(outerFile)
        }
    }

    override fun createActions(): Array<Action> {
        val buildNowAction = object : AbstractAction("加入队列并立即打包生成新 JAR") {
            override fun actionPerformed(e: ActionEvent) = stageAll(buildImmediately = true)
        }.apply {
            putValue(DEFAULT_ACTION, true)
        }
        val stageOnlyAction = object : AbstractAction("仅加入变更队列") {
            override fun actionPerformed(e: ActionEvent) = stageAll(buildImmediately = false)
        }
        return arrayOf(buildNowAction, stageOnlyAction, cancelAction)
    }

    private inner class ImportTableModel : AbstractTableModel() {
        private val cols = arrayOf("导入文件", "类全限定名", "字节码版本", "匹配状态", "目标归档位置", "提示")

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = cols.size
        override fun getColumnName(column: Int): String = cols[column]

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val r = rows[rowIndex]
            val item = r.item
            return when (columnIndex) {
                0 -> item.sourceFile.fileName.toString()
                1 -> item.metadata.fqn ?: "(无效/加密)"
                2 -> if (item.metadata.isValidClassFile) item.metadata.javaVersionLabel else item.metadata.magicHex
                3 -> when {
                    !item.metadata.isValidClassFile -> "无效"
                    item.isNewEntry -> "新增类"
                    item.matchedTargets.size > 1 -> "多处匹配(${item.matchedTargets.size})"
                    else -> "精准替换"
                }
                4 -> r.chosenTarget?.displayPath() ?: "-"
                5 -> item.versionWarning ?: "OK"
                else -> ""
            }
        }
    }
}

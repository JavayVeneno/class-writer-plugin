package com.classwriter.plugin.ui

import com.classwriter.core.compile.CompileResult
import com.classwriter.core.compile.CompilerDiagnostic
import com.classwriter.plugin.service.ClassWriterProjectService
import com.classwriter.plugin.service.EditWorkspaceContext
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.BoxLayout
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.ListSelectionModel

/**
 * Scrollable compiler diagnostics dialog with click-to-jump line navigation in the editable workspace
 * and one-click fallback to Javassist single-method patching.
 */
class CompileErrorDialog(
    private val project: Project,
    private val service: ClassWriterProjectService,
    private val ctx: EditWorkspaceContext,
    private val result: CompileResult,
    private val buildImmediatelyOnRetry: Boolean = false
) : DialogWrapper(project) {

    private val diagModel = DefaultListModel<DiagRow>()
    private val diagList = JBList(diagModel)

    private data class DiagRow(val diag: CompilerDiagnostic) {
        override fun toString(): String {
            val loc = diag.line?.let { "第 $it 行" } ?: "全局"
            return "[${diag.severity}] $loc: ${diag.message}"
        }
    }

    init {
        title = "Class Writer - javac 编译失败 (${ctx.target.displayPath()})"
        init()
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, 8)).apply {
            preferredSize = Dimension(820, 520)
        }

        val header = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(
                JBLabel("✘ javac 编译失败 (exit=${result.exitCode})").apply {
                    font = font.deriveFont(Font.BOLD, 13f)
                    foreground = JBColor(0xC62828, 0xEF5350)
                }
            )
            add(JBLabel("编译器: ${result.javacExecutable ?: "未找到"}   |   目标字节码: Java ${ctx.targetJavaVersion ?: "默认"}"))
            add(
                JBLabel("提示：双击下方错误条目可直接跳转到源码对应行；若系强混淆/复杂反编译错误，可改用「单方法补丁 (Javassist)」。").apply {
                    foreground = JBColor.GRAY
                }
            )
        }
        root.add(header, BorderLayout.NORTH)

        for (d in result.diagnostics) {
            diagModel.addElement(DiagRow(d))
        }
        diagList.selectionMode = ListSelectionModel.SINGLE_SELECTION
        if (diagModel.size() > 0) diagList.selectedIndex = 0
        diagList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) {
                    jumpToSelectedDiagnostic()
                }
            }
        })

        val rawArea = JBTextArea(result.rawOutput).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, 12)
            caretPosition = 0
        }

        val split = JSplitPane(
            JSplitPane.VERTICAL_SPLIT,
            JBScrollPane(diagList).apply { preferredSize = Dimension(800, 170) },
            JBScrollPane(rawArea).apply { preferredSize = Dimension(800, 260) }
        ).apply {
            resizeWeight = 0.35
        }

        root.add(split, BorderLayout.CENTER)
        return root
    }

    private fun jumpToSelectedDiagnostic() {
        val selected = diagList.selectedValue ?: return
        val line = selected.diag.line ?: return
        val vFile = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(ctx.workspaceFile) ?: return
        close(CANCEL_EXIT_CODE)
        OpenFileDescriptor(project, vFile, (line - 1).coerceAtLeast(0), 0).navigate(true)
    }

    override fun createActions(): Array<Action> {
        val autoFixAction = object : AbstractAction("智能修复泛型/语法并重试") {
            override fun actionPerformed(e: ActionEvent) {
                close(OK_EXIT_CODE)
                service.sanitizeWorkspaceInPlace(
                    ctx = ctx,
                    compileAndStageAfter = true,
                    buildImmediatelyAfter = buildImmediatelyOnRetry
                )
            }
        }.apply {
            putValue(DEFAULT_ACTION, true)
        }

        val jumpAction = object : AbstractAction("跳转到选中错误行") {
            override fun actionPerformed(e: ActionEvent) = jumpToSelectedDiagnostic()
        }.apply {
            isEnabled = result.diagnostics.any { it.line != null }
        }

        val methodPatchAction = object : AbstractAction("改用单方法补丁 (Javassist)") {
            override fun actionPerformed(e: ActionEvent) {
                close(CANCEL_EXIT_CODE)
                service.openMethodPatchDialog(ctx.target)
            }
        }.apply {
            isEnabled = ctx.metadata.isValidClassFile
        }

        val closeAction = object : AbstractAction("关闭") {
            override fun actionPerformed(e: ActionEvent) = close(CANCEL_EXIT_CODE)
        }

        return arrayOf(autoFixAction, jumpAction, methodPatchAction, closeAction)
    }
}

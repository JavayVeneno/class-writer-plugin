package com.classwriter.plugin.ui

import com.classwriter.core.verify.VerificationSeverity
import com.classwriter.plugin.service.BuiltArchiveInfo
import com.classwriter.plugin.service.ClassWriterProjectService
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel

class BuildResultDialog(
    project: Project,
    private val service: ClassWriterProjectService,
    private val info: BuiltArchiveInfo
) : DialogWrapper(project) {

    init {
        title = if (info.verificationReport.passed) {
            "Class Writer - 新 JAR 生成并校验通过"
        } else {
            "Class Writer - 归档校验未通过"
        }
        init()
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, 10)).apply {
            preferredSize = Dimension(720, 460)
        }

        val report = info.verificationReport
        val statusLabel = JBLabel(
            if (report.passed) {
                "✔ 校验门禁通过：检查 ${report.checkedArchiveLayers} 层归档、${report.checkedClassEntries} 个变更 Class，结构/CRC32/STORED 均完整"
            } else {
                "✘ 校验门禁未通过（${report.errors.size} 个错误）：已锁定一键替换，请检查下方详情"
            }
        ).apply {
            font = font.deriveFont(Font.BOLD, 13f)
            foreground = if (report.passed) JBColor(0x1E7E34, 0x57B96C) else JBColor(0xC62828, 0xEF5350)
            border = BorderFactory.createEmptyBorder(4, 2, 6, 2)
        }

        val headerPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(statusLabel)
            add(JBLabel("原始目标: ${info.outerFile}"))
            add(JBLabel("新生成产物: ${info.outputFile}"))
            if (info.rebuildResult.strippedSignatureLayers.isNotEmpty()) {
                add(
                    JBLabel("已剥离签名的归档层: ${info.rebuildResult.strippedSignatureLayers.joinToString(", ")}").apply {
                        foreground = JBColor(0x9C6500, 0xE5C07B)
                    }
                )
            }
        }
        root.add(headerPanel, BorderLayout.NORTH)

        val details = buildString {
            append("=== 本次变更清单 (${info.modifiedEntries.size}) ===\n")
            for (entry in info.modifiedEntries) {
                append("  ").append(entry).append('\n')
            }
            if (info.rebuildResult.warnings.isNotEmpty()) {
                append("\n=== 打包提示 ===\n")
                for (w in info.rebuildResult.warnings) {
                    append("  [WARN] ").append(w).append('\n')
                }
            }
            if (report.issues.isNotEmpty()) {
                append("\n=== 校验报告问题 (${report.issues.size}) ===\n")
                for (issue in report.issues) {
                    val tag = if (issue.severity == VerificationSeverity.ERROR) "[ERROR]" else "[WARN]"
                    append("  $tag [${issue.layer}] ${issue.entryPath ?: ""}: ${issue.message}\n")
                }
            } else {
                append("\n=== 校验详情 ===\n")
                append("  • ASM 字节码合法性检查：通过\n")
                append("  • 递归 ZIP / Central Directory / CRC32 校验：通过\n")
                append("  • BOOT-INF/lib & WEB-INF/lib STORED 规范校验：通过\n")
                append("  • MANIFEST.MF 关键启动属性校验：通过\n")
                append("  • JDK ZipFile 兼容读取校验：通过\n")
            }
        }

        val textArea = JBTextArea(details).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, 12)
            caretPosition = 0
        }
        root.add(JBScrollPane(textArea), BorderLayout.CENTER)
        return root
    }

    override fun createActions(): Array<Action> {
        val replaceAction = object : AbstractAction("一键替换原 JAR（自动备份）") {
            override fun actionPerformed(e: ActionEvent) {
                close(OK_EXIT_CODE)
                service.replaceOriginalArchive(info)
            }
        }.apply {
            isEnabled = info.verificationReport.passed
            putValue(DEFAULT_ACTION, info.verificationReport.passed)
        }

        val revealAction = object : AbstractAction("打开新 JAR 所在目录") {
            override fun actionPerformed(e: ActionEvent) {
                RevealFileAction.openFile(info.outputFile)
            }
        }

        val closeAction = object : AbstractAction("关闭") {
            override fun actionPerformed(e: ActionEvent) {
                close(CANCEL_EXIT_CODE)
            }
        }

        return arrayOf(replaceAction, revealAction, closeAction)
    }
}

package com.classwriter.plugin.ui

import com.classwriter.core.bytecode.ClassMetadata
import com.classwriter.core.bytecode.MethodSignatureInfo
import com.classwriter.core.model.ArchiveTarget
import com.classwriter.core.patch.MethodPatchMode
import com.classwriter.core.patch.MethodPatchRequest
import com.classwriter.plugin.service.ClassWriterProjectService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Entry C dialog: Javassist single-method hot-patcher for obfuscated classes where full decompilation
 * cannot cleanly pass javac.
 */
class MethodPatchDialog(
    private val project: Project,
    private val service: ClassWriterProjectService,
    private val target: ArchiveTarget,
    private val originalBytes: ByteArray,
    private val metadata: ClassMetadata
) : DialogWrapper(project) {

    private val showSyntheticCheckbox = JBCheckBox("显示 synthetic / bridge 合成方法", false)
    private val methodCombo = ComboBox<MethodItem>()
    private val modeCombo = ComboBox(arrayOf(MODE_REPLACE, MODE_BEFORE, MODE_AFTER))
    private val importPackagesField = JBTextField().apply {
        emptyText.text = "可选，逗号分隔，如: java.util, com.example.dto"
    }
    private val codeArea = JBTextArea(
        "{\n" +
            "    // 可用 Javassist 特殊变量：\$0=this, \$1/\$2...=入参, \$\$=全部参数, \$_=返回值(insertAfter)\n" +
            "    // 示例: System.out.println(\"patched arg1=\" + \$1);\n" +
            "}\n"
    ).apply {
        font = Font(Font.MONOSPACED, Font.PLAIN, 13)
        tabSize = 4
    }

    private data class MethodItem(val info: MethodSignatureInfo) {
        override fun toString(): String {
            val tags = buildList {
                if (info.isSynthetic) add("synthetic")
                if (info.isBridge) add("bridge")
            }.joinToString(",")
            val suffix = if (tags.isNotEmpty()) " [$tags]" else ""
            return "${info.displaySignature()}$suffix   — ${info.descriptor}"
        }
    }

    init {
        title = "Class Writer - 单方法热补丁 (Javassist) · ${metadata.fqn ?: target.displayPath()}"
        init()
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, 8)).apply {
            preferredSize = Dimension(820, 480)
        }

        showSyntheticCheckbox.addActionListener { populateMethods() }
        populateMethods()

        val previewDiffBtn = JButton("试编译并查看反编译 Diff").apply {
            addActionListener { previewMethodPatchDiff() }
        }

        val form = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("目标类:"), JBLabel("${target.displayPath()}  [${metadata.javaVersionLabel}]"), 1, false)
            .addLabeledComponent(JBLabel("目标方法:"), methodCombo, 1, false)
            .addComponent(showSyntheticCheckbox, 1)
            .addLabeledComponent(JBLabel("补丁模式:"), modeCombo, 1, false)
            .addLabeledComponent(JBLabel("额外导包:"), importPackagesField, 1, false)
            .addLabeledComponent(JBLabel("预览校验:"), previewDiffBtn, 1, false)
            .panel

        root.add(form, BorderLayout.NORTH)
        root.add(JBScrollPane(codeArea), BorderLayout.CENTER)
        return root
    }

    private fun populateMethods() {
        val includeSynth = showSyntheticCheckbox.isSelected
        methodCombo.removeAllItems()
        val eligible = metadata.methods.filter { m ->
            !m.isAbstract && !m.isNative && m.name != "<clinit>" &&
                (includeSynth || (!m.isSynthetic && !m.isBridge))
        }
        for (m in eligible) {
            methodCombo.addItem(MethodItem(m))
        }
    }

    private fun buildRequest(): MethodPatchRequest? {
        val selected = methodCombo.selectedItem as? MethodItem
        if (selected == null) {
            Messages.showWarningDialog(project, "没有可用的可修改方法。", "Class Writer")
            return null
        }
        val code = codeArea.text.trim()
        if (code.isEmpty()) {
            Messages.showWarningDialog(project, "请输入 Javassist 方法体代码片段。", "Class Writer")
            return null
        }
        val mode = when (modeCombo.selectedItem) {
            MODE_BEFORE -> MethodPatchMode.INSERT_BEFORE
            MODE_AFTER -> MethodPatchMode.INSERT_AFTER
            else -> MethodPatchMode.REPLACE_BODY
        }
        val imports = importPackagesField.text
            .split(',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        return MethodPatchRequest(
            originalClassBytes = originalBytes,
            methodName = selected.info.name,
            methodDescriptor = selected.info.descriptor,
            mode = mode,
            codeSnippet = code,
            importedPackages = imports
        )
    }

    private fun previewMethodPatchDiff() {
        val req = buildRequest() ?: return
        com.intellij.openapi.progress.ProgressManager.getInstance().run(
            object : com.intellij.openapi.progress.Task.Backgroundable(project, "Javassist 试编译校验...", true) {
                override fun run(indicator: com.intellij.openapi.progress.ProgressIndicator) {
                    val settings = com.classwriter.plugin.settings.ClassWriterSettings.getInstance()
                    val projectCp = service.collectProjectClasspath()
                    val extractor = com.classwriter.core.compile.ClasspathExtractor(
                        settings.resolveWorkRootDir().resolve("classpath-cache")
                    )
                    val fullCp = extractor.extractClasspath(target, projectCp)
                    val res = com.classwriter.core.patch.JavassistMethodPatcher().patchMethod(req.copy(classpath = fullCp))
                    val patchedBytes = res.patchedBytes
                    if (res.success && patchedBytes != null) {
                        service.showClassDiff(
                            title = "Javassist 单方法补丁 Diff: ${req.methodName}${req.methodDescriptor}",
                            oldBytes = originalBytes,
                            newBytes = patchedBytes
                        )
                    } else {
                        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater {
                            Messages.showErrorDialog(
                                project,
                                "Javassist 编译失败：\n${res.errorMessage}\n\n提示：Javassist 不支持 Java 8 Lambda 与泛型菱形语法，请使用显式类型或全限定类名。",
                                "Class Writer - 单方法补丁失败"
                            )
                        }
                    }
                }
            }
        )
    }

    private fun applyPatch(buildImmediately: Boolean) {
        val req = buildRequest() ?: return
        service.executeMethodPatch(target, req, buildImmediately) { result ->
            if (result.success) {
                close(OK_EXIT_CODE)
            } else {
                Messages.showErrorDialog(
                    project,
                    "Javassist 补丁失败：\n${result.errorMessage}",
                    "Class Writer - 单方法补丁失败"
                )
            }
        }
    }

    override fun createActions(): Array<Action> {
        val applyAndBuild = object : AbstractAction("应用并立即生成新 JAR") {
            override fun actionPerformed(e: ActionEvent) = applyPatch(buildImmediately = true)
        }.apply {
            putValue(DEFAULT_ACTION, true)
        }
        val applyStage = object : AbstractAction("应用并加入变更队列") {
            override fun actionPerformed(e: ActionEvent) = applyPatch(buildImmediately = false)
        }
        return arrayOf(applyAndBuild, applyStage, cancelAction)
    }

    companion object {
        private const val MODE_REPLACE = "替换整个方法体 (setBody)"
        private const val MODE_BEFORE = "在方法开头插入代码 (insertBefore)"
        private const val MODE_AFTER = "在方法末尾插入代码 (insertAfter)"
    }
}

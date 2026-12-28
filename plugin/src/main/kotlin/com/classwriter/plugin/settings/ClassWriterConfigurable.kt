package com.classwriter.plugin.settings

import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel

class ClassWriterConfigurable : Configurable {

    private var rootPanel: JPanel? = null
    private lateinit var jdkModeCombo: ComboBox<String>
    private lateinit var customJdkField: TextFieldWithBrowseButton
    private lateinit var extraArgsField: JBTextField
    private lateinit var useReleaseCheckbox: JBCheckBox
    private lateinit var signaturePolicyCombo: ComboBox<String>
    private lateinit var outputModeCombo: ComboBox<String>
    private lateinit var customOutputDirField: TextFieldWithBrowseButton
    private lateinit var backupDirField: TextFieldWithBrowseButton
    private lateinit var maxBackupsSpinner: JSpinner

    override fun getDisplayName(): String = "Class Writer"

    override fun createComponent(): JComponent {
        jdkModeCombo = ComboBox(arrayOf(JDK_MODE_PROJECT_LABEL, JDK_MODE_CUSTOM_LABEL))
        customJdkField = createFolderBrowseField(
            "选择自定义 JDK 目录",
            "请选择包含 bin/javac 的 JDK 根目录（支持标准 JDK 或企业定制 JDK）"
        )
        extraArgsField = JBTextField().apply {
            emptyText.text = "例如: -J-javaagent:/path/to/agent.jar -Xlint:none"
        }
        useReleaseCheckbox = JBCheckBox("JDK 9+ 优先使用 --release 对齐目标字节码版本（若引用 sun.misc 等内部 API 可取消勾选）")

        signaturePolicyCombo = ComboBox(arrayOf(SIG_PROMPT_LABEL, SIG_STRIP_LABEL, SIG_KEEP_LABEL))
        outputModeCombo = ComboBox(arrayOf(OUT_SAME_DIR_LABEL, OUT_CUSTOM_DIR_LABEL))

        customOutputDirField = createFolderBrowseField("选择新 JAR 默认输出目录", null)
        backupDirField = createFolderBrowseField("选择原 JAR 备份目录（留空则使用 IDEA 系统目录）", null)
        maxBackupsSpinner = JSpinner(SpinnerNumberModel(10, 1, 100, 1))

        jdkModeCombo.addActionListener { updateEnabledStates() }
        outputModeCombo.addActionListener { updateEnabledStates() }

        val form = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("编译 JDK 来源:"), jdkModeCombo, 1, false)
            .addLabeledComponent(JBLabel("自定义 JDK 路径:"), customJdkField, 1, false)
            .addLabeledComponent(JBLabel("额外 javac / JVM 参数:"), extraArgsField, 1, false)
            .addComponent(useReleaseCheckbox, 1)
            .addSeparator(8)
            .addLabeledComponent(JBLabel("签名 JAR 处理策略:"), signaturePolicyCombo, 1, false)
            .addLabeledComponent(JBLabel("新 JAR 输出位置:"), outputModeCombo, 1, false)
            .addLabeledComponent(JBLabel("自定义输出目录:"), customOutputDirField, 1, false)
            .addSeparator(8)
            .addLabeledComponent(JBLabel("原 JAR 备份目录:"), backupDirField, 1, false)
            .addLabeledComponent(JBLabel("单目标保留最大备份数:"), maxBackupsSpinner, 1, false)
            .addComponentFillVertically(JPanel(), 0)
            .panel

        val container = JPanel(BorderLayout())
        container.add(form, BorderLayout.NORTH)
        rootPanel = container
        reset()
        return container
    }

    private fun createFolderBrowseField(title: String, description: String?): TextFieldWithBrowseButton {
        val field = TextFieldWithBrowseButton()
        field.addActionListener {
            val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor().apply {
                this.title = title
                if (description != null) this.description = description
            }
            FileChooser.chooseFile(descriptor, null, null)?.let { chosen ->
                field.text = chosen.path
            }
        }
        return field
    }

    private fun updateEnabledStates() {
        customJdkField.isEnabled = jdkModeCombo.selectedItem == JDK_MODE_CUSTOM_LABEL
        customOutputDirField.isEnabled = outputModeCombo.selectedItem == OUT_CUSTOM_DIR_LABEL
    }

    override fun isModified(): Boolean {
        val s = ClassWriterSettings.getInstance()
        return selectedJdkMode() != s.jdkMode ||
            customJdkField.text.trim() != s.customJdkHome ||
            extraArgsField.text.trim() != s.extraJavacArgs ||
            useReleaseCheckbox.isSelected != s.useReleaseFlag ||
            selectedSigPolicy() != s.signaturePolicy ||
            selectedOutputMode() != s.outputMode ||
            customOutputDirField.text.trim() != s.customOutputDir ||
            backupDirField.text.trim() != s.backupDir ||
            (maxBackupsSpinner.value as Int) != s.maxBackupsPerTarget
    }

    override fun apply() {
        val s = ClassWriterSettings.getInstance()
        s.jdkMode = selectedJdkMode()
        s.customJdkHome = customJdkField.text.trim()
        s.extraJavacArgs = extraArgsField.text.trim()
        s.useReleaseFlag = useReleaseCheckbox.isSelected
        s.signaturePolicy = selectedSigPolicy()
        s.outputMode = selectedOutputMode()
        s.customOutputDir = customOutputDirField.text.trim()
        s.backupDir = backupDirField.text.trim()
        s.maxBackupsPerTarget = maxBackupsSpinner.value as Int
    }

    override fun reset() {
        val s = ClassWriterSettings.getInstance()
        jdkModeCombo.selectedItem = if (s.jdkMode == ClassWriterSettings.JDK_MODE_CUSTOM) {
            JDK_MODE_CUSTOM_LABEL
        } else {
            JDK_MODE_PROJECT_LABEL
        }
        customJdkField.text = s.customJdkHome
        extraArgsField.text = s.extraJavacArgs
        useReleaseCheckbox.isSelected = s.useReleaseFlag
        signaturePolicyCombo.selectedItem = when (s.signaturePolicy) {
            ClassWriterSettings.SIG_POLICY_STRIP -> SIG_STRIP_LABEL
            ClassWriterSettings.SIG_POLICY_KEEP -> SIG_KEEP_LABEL
            else -> SIG_PROMPT_LABEL
        }
        outputModeCombo.selectedItem = if (s.outputMode == ClassWriterSettings.OUTPUT_MODE_CUSTOM_DIR) {
            OUT_CUSTOM_DIR_LABEL
        } else {
            OUT_SAME_DIR_LABEL
        }
        customOutputDirField.text = s.customOutputDir
        backupDirField.text = s.backupDir
        maxBackupsSpinner.value = s.maxBackupsPerTarget.coerceIn(1, 100)
        updateEnabledStates()
    }

    override fun disposeUIResources() {
        rootPanel = null
    }

    private fun selectedJdkMode(): String =
        if (jdkModeCombo.selectedItem == JDK_MODE_CUSTOM_LABEL) ClassWriterSettings.JDK_MODE_CUSTOM
        else ClassWriterSettings.JDK_MODE_PROJECT

    private fun selectedSigPolicy(): String = when (signaturePolicyCombo.selectedItem) {
        SIG_STRIP_LABEL -> ClassWriterSettings.SIG_POLICY_STRIP
        SIG_KEEP_LABEL -> ClassWriterSettings.SIG_POLICY_KEEP
        else -> ClassWriterSettings.SIG_POLICY_PROMPT
    }

    private fun selectedOutputMode(): String =
        if (outputModeCombo.selectedItem == OUT_CUSTOM_DIR_LABEL) ClassWriterSettings.OUTPUT_MODE_CUSTOM_DIR
        else ClassWriterSettings.OUTPUT_MODE_SAME_DIR

    companion object {
        private const val JDK_MODE_PROJECT_LABEL = "跟随当前项目 SDK（Project SDK）"
        private const val JDK_MODE_CUSTOM_LABEL = "使用自定义 JDK"

        private const val SIG_PROMPT_LABEL = "检测到签名时弹窗询问（推荐）"
        private const val SIG_STRIP_LABEL = "自动剥离受影响层的签名（保留 Main-Class/Start-Class）"
        private const val SIG_KEEP_LABEL = "保持原样（可能导致 JVM SecurityException）"

        private const val OUT_SAME_DIR_LABEL = "原 JAR 同目录生成带时间戳新 JAR"
        private const val OUT_CUSTOM_DIR_LABEL = "统一输出到自定义目录"
    }
}

package com.classwriter.plugin.settings

import com.classwriter.core.model.SignaturePolicy
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil
import java.nio.file.Path
import java.nio.file.Paths

@Service(Service.Level.APP)
@State(
    name = "ClassWriterSettings",
    storages = [Storage("class-writer-plugin.xml")]
)
class ClassWriterSettings : PersistentStateComponent<ClassWriterSettings> {

    /** "PROJECT_SDK" or "CUSTOM_JDK" */
    var jdkMode: String = JDK_MODE_PROJECT

    /** Path to a custom JDK (such as a decrypting JDK) when jdkMode == CUSTOM_JDK */
    var customJdkHome: String = ""

    /** Extra arguments passed to javac (supports -J-javaagent:... and normal javac flags) */
    var extraJavacArgs: String = ""

    /** Whether to use --release on JDK 9+ (disable if compiling code referencing sun.misc.* / internal APIs) */
    var useReleaseFlag: Boolean = true

    /** "PROMPT", "STRIP", or "KEEP" */
    var signaturePolicy: String = SIG_POLICY_PROMPT

    /** "SAME_DIR" or "CUSTOM_DIR" */
    var outputMode: String = OUTPUT_MODE_SAME_DIR

    /** Output directory when outputMode == CUSTOM_DIR */
    var customOutputDir: String = ""

    /** Custom backup directory; blank uses IDEA system path */
    var backupDir: String = ""

    /** Maximum number of backups retained per target archive */
    var maxBackupsPerTarget: Int = 10

    override fun getState(): ClassWriterSettings = this

    override fun loadState(state: ClassWriterSettings) {
        XmlSerializerUtil.copyBean(state, this)
    }

    fun resolveBackupDir(): Path {
        return if (backupDir.isNotBlank()) {
            Paths.get(backupDir.trim())
        } else {
            Paths.get(PathManager.getSystemPath(), "class-writer-plugin", "backups")
        }
    }

    fun resolveWorkRootDir(): Path =
        Paths.get(PathManager.getSystemPath(), "class-writer-plugin")

    fun resolveSignaturePolicy(): SignaturePolicy = when (signaturePolicy) {
        SIG_POLICY_STRIP -> SignaturePolicy.STRIP_SIGNATURES
        SIG_POLICY_KEEP -> SignaturePolicy.KEEP_AS_IS
        else -> SignaturePolicy.PROMPT_OR_FAIL
    }

    companion object {
        const val JDK_MODE_PROJECT = "PROJECT_SDK"
        const val JDK_MODE_CUSTOM = "CUSTOM_JDK"

        const val SIG_POLICY_PROMPT = "PROMPT"
        const val SIG_POLICY_STRIP = "STRIP"
        const val SIG_POLICY_KEEP = "KEEP"

        const val OUTPUT_MODE_SAME_DIR = "SAME_DIR"
        const val OUTPUT_MODE_CUSTOM_DIR = "CUSTOM_DIR"

        fun getInstance(): ClassWriterSettings =
            ApplicationManager.getApplication().getService(ClassWriterSettings::class.java)
    }
}

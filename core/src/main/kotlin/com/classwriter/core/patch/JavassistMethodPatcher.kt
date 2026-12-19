package com.classwriter.core.patch

import com.classwriter.core.bytecode.ClassMetadataInspector
import com.classwriter.core.verify.ArchiveVerifier
import com.classwriter.core.verify.VerificationIssue
import com.classwriter.core.verify.VerificationSeverity
import javassist.ByteArrayClassPath
import javassist.ClassPath
import javassist.ClassPool
import javassist.CtBehavior
import java.nio.file.Files
import java.nio.file.Path

enum class MethodPatchMode {
    REPLACE_BODY,
    INSERT_BEFORE,
    INSERT_AFTER
}

data class MethodPatchRequest(
    val originalClassBytes: ByteArray,
    val methodName: String,
    /** Exact JVM descriptor, e.g. "(Ljava/lang/String;)Z" or "()V" for constructors. */
    val methodDescriptor: String,
    val mode: MethodPatchMode,
    /** Javassist statement/block source, e.g. "{ return true; }" or "System.out.println($1);" */
    val codeSnippet: String,
    val classpath: List<Path> = emptyList(),
    val importedPackages: List<String> = emptyList()
)

data class MethodPatchResult(
    val success: Boolean,
    val patchedBytes: ByteArray?,
    val errorMessage: String? = null,
    val verificationIssues: List<VerificationIssue> = emptyList()
)

/**
 * Single-method bytecode hot-patcher powered by Javassist.
 * Ideal for obfuscated classes where full decompilation cannot be compiled by javac:
 * modifies ONLY the targeted method while keeping all other methods, fields, annotations,
 * bridge/synthetic methods, and original classfile version completely intact.
 *
 * Uses an isolated ClassPool and explicitly closes all JarClassPath handles to prevent
 * Windows file handle leaks.
 */
class JavassistMethodPatcher {

    private val verifier = ArchiveVerifier()

    fun patchMethod(request: MethodPatchRequest): MethodPatchResult {
        val meta = ClassMetadataInspector.inspect(request.originalClassBytes)
        if (!meta.isValidClassFile || meta.fqn == null) {
            return MethodPatchResult(
                success = false,
                patchedBytes = null,
                errorMessage = meta.parseError ?: "Original class bytes are not a valid JVM classfile"
            )
        }

        val pool = ClassPool(false)
        pool.appendSystemPath()
        val addedClassPaths = mutableListOf<ClassPath>()
        try {
            val targetCp = ByteArrayClassPath(meta.fqn, request.originalClassBytes)
            pool.insertClassPath(targetCp)
            addedClassPaths.add(targetCp)

            for (cpEntry in request.classpath) {
                if (!Files.exists(cpEntry)) continue
                val isSupported = Files.isDirectory(cpEntry) ||
                    cpEntry.fileName.toString().endsWith(".jar", ignoreCase = true) ||
                    cpEntry.fileName.toString().endsWith(".zip", ignoreCase = true)
                if (!isSupported) continue
                val cp = pool.appendClassPath(cpEntry.toAbsolutePath().normalize().toString())
                addedClassPaths.add(cp)
            }

            if (!meta.packageName.isNullOrBlank()) {
                pool.importPackage(meta.packageName)
            }
            for (pkg in request.importedPackages) {
                if (pkg.isNotBlank()) pool.importPackage(pkg.trim())
            }

            val ctClass = pool.get(meta.fqn)
            try {
                if (ctClass.isFrozen) {
                    ctClass.defrost()
                }
                val behavior: CtBehavior = if (request.methodName == "<init>") {
                    ctClass.getConstructor(request.methodDescriptor)
                } else {
                    ctClass.getMethod(request.methodName, request.methodDescriptor)
                }

                when (request.mode) {
                    MethodPatchMode.REPLACE_BODY -> behavior.setBody(request.codeSnippet)
                    MethodPatchMode.INSERT_BEFORE -> behavior.insertBefore(request.codeSnippet)
                    MethodPatchMode.INSERT_AFTER -> behavior.insertAfter(request.codeSnippet)
                }

                val patchedBytes = ctClass.toBytecode()

                // Validate produced bytecode immediately with ASM CheckClassAdapter
                val issues = mutableListOf<VerificationIssue>()
                verifier.validateClassBytes(
                    bytes = patchedBytes,
                    layer = meta.fqn,
                    entryPath = "${meta.internalName}.class",
                    expectedMaxMajorVersion = meta.majorVersion,
                    issues = issues
                )
                val errors = issues.filter { it.severity == VerificationSeverity.ERROR }
                if (errors.isNotEmpty()) {
                    return MethodPatchResult(
                        success = false,
                        patchedBytes = null,
                        errorMessage = "Bytecode verification failed: ${errors.joinToString("; ") { it.message }}",
                        verificationIssues = issues
                    )
                }
                return MethodPatchResult(
                    success = true,
                    patchedBytes = patchedBytes,
                    verificationIssues = issues
                )
            } finally {
                ctClass.detach()
            }
        } catch (ex: Exception) {
            return MethodPatchResult(
                success = false,
                patchedBytes = null,
                errorMessage = ex.message ?: ex.javaClass.simpleName
            )
        } finally {
            // Explicitly remove and close every added ClassPath so no JAR handle stays open on Windows!
            for (cp in addedClassPaths) {
                try {
                    pool.removeClassPath(cp)
                } catch (_: Exception) {
                }
            }
        }
    }
}

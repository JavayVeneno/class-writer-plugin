package com.classwriter.core.compile

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.model.ArchiveTarget
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class CompileRequest(
    val sourceCode: String,
    /** Class FQN, e.g. "com.example.Foo" (used to place the .java file in the matching package directory). */
    val classFqn: String,
    val classpath: List<Path>,
    /** Optional JDK home directory (Project SDK or custom decrypting JDK). Falls back to current JVM JDK. */
    val jdkHome: Path? = null,
    /** Target Java release version (e.g. 8, 11, 17). Null uses compiler default. */
    val targetJavaVersion: Int? = null,
    /** Prefer --release on JDK 9+; disable if compiling against internal sun.* APIs. */
    val useReleaseFlag: Boolean = true,
    /** Preserve -parameters attribute when original class had MethodParameters. */
    val emitParameters: Boolean = false,
    /** Extra javac / JVM flags (e.g. "-J-javaagent:C:/decrypt/agent.jar -Xlint:none"). */
    val extraJavacArgs: List<String> = emptyList(),
    /** Force English javac diagnostic locale (-J-Duser.language=en -J-Duser.country=US) for deterministic parsing. */
    val forceEnglishLocale: Boolean = false,
    val timeoutSeconds: Long = 120L
)

data class CompilerDiagnostic(
    val severity: String,
    val line: Int?,
    val message: String,
    /** 1-based column extracted from javac's `^` caret line when available. */
    val column: Int? = null,
    /** Indented detail lines following the error header (e.g. required:, found:, reason:). */
    val details: List<String> = emptyList()
)

data class CompiledClassOutput(
    val relativeClassPath: String,
    val bytes: ByteArray
)

data class CompileResult(
    val success: Boolean,
    val exitCode: Int,
    val compiledClasses: List<CompiledClassOutput>,
    val diagnostics: List<CompilerDiagnostic>,
    val rawOutput: String,
    val javacExecutable: Path?,
    val javacMajorVersion: Int?
)

/**
 * Compiles edited Java source files using an external JDK's `javac` process (supporting Project SDK
 * and custom decrypting JDKs with custom -J flags), using `@argfile` to avoid Windows command-line limits.
 */
class ExternalJavacCompiler {

    private val javacVersionCache = ConcurrentHashMap<String, Int>()

    fun compile(request: CompileRequest): CompileResult {
        val javacExe = resolveJavacExecutable(request.jdkHome)
            ?: return CompileResult(
                success = false,
                exitCode = -1,
                compiledClasses = emptyList(),
                diagnostics = listOf(
                    CompilerDiagnostic(
                        "ERROR",
                        null,
                        "Unable to locate javac executable. Please configure a valid JDK (not JRE) in Settings -> Tools -> Class Writer."
                    )
                ),
                rawOutput = "javac not found for jdkHome=${request.jdkHome}",
                javacExecutable = null,
                javacMajorVersion = null
            )

        val javacMajor = detectJavacMajorVersion(javacExe)
        val workDir = Files.createTempDirectory("class-writer-javac-")
        try {
            val srcRoot = workDir.resolve("src")
            val outRoot = workDir.resolve("out")
            Files.createDirectories(srcRoot)
            Files.createDirectories(outRoot)

            val relJavaPath = request.classFqn.replace('.', '/') + ".java"
            val sourceFile = srcRoot.resolve(relJavaPath)
            Files.createDirectories(sourceFile.parent)
            Files.writeString(sourceFile, request.sourceCode, StandardCharsets.UTF_8)

            // Build @argfile (forward slashes avoid backslash escaping quirks in javac argfiles on Windows)
            val argLines = mutableListOf<String>()
            argLines.add("-encoding")
            argLines.add("UTF-8")
            argLines.add("-g")
            if (request.emitParameters && (javacMajor == null || javacMajor >= 8)) {
                argLines.add("-parameters")
            }

            applyTargetVersionFlags(
                argLines = argLines,
                targetJavaVersion = request.targetJavaVersion,
                javacMajor = javacMajor,
                useReleaseFlag = request.useReleaseFlag
            )

            // Non-J extra args go into @argfile; -J* JVM options MUST go directly on command line!
            val jvmPassThroughArgs = mutableListOf<String>()
            var hasExplicitEncoding = false
            for (extra in request.extraJavacArgs) {
                val trimmed = extra.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("-J")) {
                    if (trimmed.contains("-Dfile.encoding=")) hasExplicitEncoding = true
                    jvmPassThroughArgs.add(trimmed)
                } else {
                    argLines.add(quoteArgFileToken(trimmed))
                }
            }
            // Force UTF-8 console output on Windows (prevents GBK mojibake in JDK 8 javac diagnostics)
            if (!hasExplicitEncoding) {
                jvmPassThroughArgs.add(0, "-J-Dfile.encoding=UTF-8")
            }
            if (request.forceEnglishLocale) {
                if (jvmPassThroughArgs.none { it.contains("-Duser.language=") }) {
                    jvmPassThroughArgs.add("-J-Duser.language=en")
                }
                if (jvmPassThroughArgs.none { it.contains("-Duser.country=") }) {
                    jvmPassThroughArgs.add("-J-Duser.country=US")
                }
            }

            if (request.classpath.isNotEmpty()) {
                val cpString = request.classpath
                    .map { it.toAbsolutePath().normalize().toString().replace('\\', '/') }
                    .distinct()
                    .joinToString(File.pathSeparator)
                argLines.add("-classpath")
                argLines.add(quoteArgFileToken(cpString))
            }

            argLines.add("-d")
            argLines.add(quoteArgFileToken(outRoot.toAbsolutePath().normalize().toString().replace('\\', '/')))
            argLines.add(quoteArgFileToken(sourceFile.toAbsolutePath().normalize().toString().replace('\\', '/')))

            val argFile = workDir.resolve("javac-args.txt")
            Files.writeString(argFile, argLines.joinToString("\n"), StandardCharsets.UTF_8)

            val cmd = mutableListOf(javacExe.toAbsolutePath().normalize().toString())
            cmd.addAll(jvmPassThroughArgs)
            cmd.add("@${argFile.toAbsolutePath().normalize()}")

            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val rawBytes = proc.inputStream.use { it.readBytes() }
            val finished = proc.waitFor(request.timeoutSeconds, TimeUnit.SECONDS)
            val rawDecoded = decodeProcessOutput(rawBytes)
            val cleanOutput = normalizeTempPaths(rawDecoded, srcRoot)
            if (!finished) {
                proc.destroyForcibly()
                return CompileResult(
                    success = false,
                    exitCode = -2,
                    compiledClasses = emptyList(),
                    diagnostics = listOf(CompilerDiagnostic("ERROR", null, "javac timed out after ${request.timeoutSeconds}s")),
                    rawOutput = cleanOutput,
                    javacExecutable = javacExe,
                    javacMajorVersion = javacMajor
                )
            }

            val exitCode = proc.exitValue()
            val diagnostics = parseDiagnostics(cleanOutput)
            val compiled = if (exitCode == 0) collectCompiledClasses(outRoot) else emptyList()

            return CompileResult(
                success = exitCode == 0 && compiled.isNotEmpty(),
                exitCode = exitCode,
                compiledClasses = compiled,
                diagnostics = diagnostics,
                rawOutput = cleanOutput,
                javacExecutable = javacExe,
                javacMajorVersion = javacMajor
            )
        } finally {
            ArchiveInspector.deleteRecursivelyQuietly(workDir)
        }
    }

    fun resolveJavacExecutable(jdkHome: Path?): Path? {
        val exeName = if (isWindows()) "javac.exe" else "javac"
        val candidates = mutableListOf<Path>()

        if (jdkHome != null) {
            candidates.add(jdkHome.resolve("bin").resolve(exeName))
            candidates.add(jdkHome.resolve(exeName))
            // Handle case where user pointed to <jdk>/jre
            jdkHome.parent?.let { candidates.add(it.resolve("bin").resolve(exeName)) }
        }
        System.getProperty("java.home")?.let { currentHome ->
            val p = Paths.get(currentHome)
            candidates.add(p.resolve("bin").resolve(exeName))
            p.parent?.let { candidates.add(it.resolve("bin").resolve(exeName)) }
        }
        System.getenv("JAVA_HOME")?.let { envHome ->
            if (envHome.isNotBlank()) {
                candidates.add(Paths.get(envHome).resolve("bin").resolve(exeName))
            }
        }

        return candidates.firstOrNull { Files.isRegularFile(it) }
    }

    fun detectJavacMajorVersion(javacExe: Path): Int? {
        val key = javacExe.toAbsolutePath().normalize().toString()
        javacVersionCache[key]?.let { return it }
        return try {
            val pb = ProcessBuilder(key, "-version")
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            proc.waitFor(15, TimeUnit.SECONDS)
            val parsed = parseJavacVersionOutput(out)
            if (parsed != null) javacVersionCache[key] = parsed
            parsed
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseJavacVersionOutput(output: String): Int? {
        // Examples: "javac 1.8.0_65", "javac 17.0.21", "javac 11.0.20"
        val match = Regex("javac\\s+(?:1\\.)?(\\d+)").find(output) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun applyTargetVersionFlags(
        argLines: MutableList<String>,
        targetJavaVersion: Int?,
        javacMajor: Int?,
        useReleaseFlag: Boolean
    ) {
        if (targetJavaVersion == null) return
        val effectiveTarget = if (javacMajor != null && targetJavaVersion > javacMajor) {
            // Cannot ask JDK 8 javac to emit Java 17 bytecode; cap at compiler version
            javacMajor
        } else {
            targetJavaVersion
        }

        if (javacMajor != null && javacMajor >= 9 && useReleaseFlag && effectiveTarget >= 7) {
            // Note: JDK 17+ dropped --release 6/7 in some builds (JDK 17 supports >= 7, JDK 21 supports >= 8)
            val minRelease = if (javacMajor >= 20) 8 else 7
            if (effectiveTarget >= minRelease) {
                argLines.add("--release")
                argLines.add(effectiveTarget.toString())
                return
            }
        }

        val verStr = if (effectiveTarget <= 8) "1.$effectiveTarget" else effectiveTarget.toString()
        argLines.add("-source")
        argLines.add(verStr)
        argLines.add("-target")
        argLines.add(verStr)
    }

    private fun collectCompiledClasses(outRoot: Path): List<CompiledClassOutput> {
        val result = mutableListOf<CompiledClassOutput>()
        Files.walk(outRoot).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }
                .sorted()
                .forEach { file ->
                    val rel = ArchiveTarget.normalizeZipPath(outRoot.relativize(file).toString())
                    result.add(CompiledClassOutput(rel, Files.readAllBytes(file)))
                }
        }
        return result
    }

    internal fun parseDiagnostics(rawOutput: String): List<CompilerDiagnostic> {
        val result = mutableListOf<CompilerDiagnostic>()
        val headerRegex = Regex("^.+\\.java:(\\d+):\\s*(error|warning|错误|警告):\\s*(.+)$", RegexOption.IGNORE_CASE)
        val summaryRegex = Regex("^\\d+\\s+(errors?|warnings?|个错误|个警告)$", RegexOption.IGNORE_CASE)
        val lines = rawOutput.lines()

        var i = 0
        while (i < lines.size) {
            val rawLine = lines[i]
            val match = headerRegex.find(rawLine.trim())
            if (match != null) {
                val lineNo = match.groupValues[1].toIntOrNull()
                val rawKind = match.groupValues[2].lowercase()
                val severity = if (rawKind == "warning" || rawKind == "警告") "WARNING" else "ERROR"
                val message = match.groupValues[3].trim()

                var caretCol: Int? = null
                val details = mutableListOf<String>()
                var j = i + 1
                var sawSourceLine = false
                while (j < lines.size) {
                    val nextLine = lines[j]
                    val nextTrim = nextLine.trim()
                    if (headerRegex.matches(nextTrim) || summaryRegex.matches(nextTrim)) break
                    if (nextTrim.startsWith("Note:") || nextTrim.startsWith("注:")) break

                    if (!sawSourceLine && caretCol == null && j + 1 < lines.size) {
                        val afterNext = lines[j + 1]
                        val caretPos = extractCaretColumn(afterNext)
                        if (caretPos != null) {
                            sawSourceLine = true
                            caretCol = caretPos
                            j += 2
                            continue
                        }
                    }
                    if (nextTrim.isNotEmpty()) {
                        details.add(nextTrim)
                    }
                    j++
                }
                result.add(CompilerDiagnostic(severity, lineNo, message, caretCol, details))
                i = j
            } else {
                i++
            }
        }
        if (result.isEmpty() && rawOutput.isNotBlank()) {
            result.add(CompilerDiagnostic("INFO", null, rawOutput.trim()))
        }
        return result
    }

    private fun extractCaretColumn(line: String): Int? {
        val idx = line.indexOf('^')
        if (idx < 0) return null
        // Caret line must consist only of whitespace and '^'
        for (c in line) {
            if (c != ' ' && c != '\t' && c != '^') return null
        }
        return idx + 1 // 1-based column
    }

    private fun quoteArgFileToken(token: String): String {
        val escaped = token.replace("\"", "\\\"")
        return "\"$escaped\""
    }

    internal fun decodeProcessOutput(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            val fallback = try {
                Charset.forName("GB18030")
            } catch (_: Exception) {
                Charset.defaultCharset()
            }
            String(bytes, fallback)
        }
    }

    private fun normalizeTempPaths(output: String, srcRoot: Path): String {
        val absWin = srcRoot.toAbsolutePath().normalize().toString()
        val absSlash = absWin.replace('\\', '/')
        return output
            .replace("$absWin\\", "")
            .replace("$absSlash/", "")
            .replace(absWin, "")
            .replace(absSlash, "")
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name", "").lowercase().contains("win")

    companion object {
        fun splitCommandArgs(raw: String): List<String> {
            val args = mutableListOf<String>()
            val current = StringBuilder()
            var inQuotes = false
            var quoteChar = '"'
            for (ch in raw) {
                when {
                    inQuotes -> {
                        if (ch == quoteChar) {
                            inQuotes = false
                        } else {
                            current.append(ch)
                        }
                    }
                    ch == '"' || ch == '\'' -> {
                        inQuotes = true
                        quoteChar = ch
                    }
                    ch.isWhitespace() -> {
                        if (current.isNotEmpty()) {
                            args.add(current.toString())
                            current.setLength(0)
                        }
                    }
                    else -> current.append(ch)
                }
            }
            if (current.isNotEmpty()) {
                args.add(current.toString())
            }
            return args
        }
    }
}

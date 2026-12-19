package com.classwriter.core.compile

data class SanitizeResult(
    val sanitizedSource: String,
    val fixesApplied: List<String>
)

/**
 * Automatically repairs deterministic, well-known syntax defects emitted by IntelliJ's Fernflower
 * decompiler (such as raw JVM array type descriptor casts like `([[B)` or `([Ljava/lang/String;)`)
 * while strictly ignoring string literals, character literals, and comments.
 */
object DecompiledSourceSanitizer {

    private val JVM_ARRAY_CAST_REGEX = Regex(
        """\(\s*(\[+(?:[BCDFIJSZ]|L[A-Za-z0-9_$/]+;))\s*\)"""
    )

    fun sanitize(source: String): SanitizeResult {
        val fixes = mutableListOf<String>()
        val out = StringBuilder(source.length + 64)
        var i = 0
        val n = source.length

        while (i < n) {
            val ch = source[i]

            // 1. Line comment // ...
            if (ch == '/' && i + 1 < n && source[i + 1] == '/') {
                val start = i
                i += 2
                while (i < n && source[i] != '\n') i++
                out.append(source, start, i)
                continue
            }

            // 2. Block comment /* ... */
            if (ch == '/' && i + 1 < n && source[i + 1] == '*') {
                val start = i
                i += 2
                while (i + 1 < n && !(source[i] == '*' && source[i + 1] == '/')) i++
                if (i + 1 < n) i += 2 else i = n
                out.append(source, start, i)
                continue
            }

            // 3. String literal "..." (including Java text blocks """...""")
            if (ch == '"') {
                val start = i
                if (i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                    i += 3
                    while (i + 2 < n && !(source[i] == '"' && source[i + 1] == '"' && source[i + 2] == '"')) {
                        if (source[i] == '\\' && i + 1 < n) i += 2 else i++
                    }
                    if (i + 2 < n) i += 3 else i = n
                } else {
                    i++
                    while (i < n && source[i] != '"') {
                        if (source[i] == '\\' && i + 1 < n) i += 2 else i++
                    }
                    if (i < n) i++
                }
                out.append(source, start, i)
                continue
            }

            // 4. Char literal '...'
            if (ch == '\'') {
                val start = i
                i++
                while (i < n && source[i] != '\'') {
                    if (source[i] == '\\' && i + 1 < n) i += 2 else i++
                }
                if (i < n) i++
                out.append(source, start, i)
                continue
            }

            // 5. Check for Fernflower JVM array descriptor cast: ([[B) / ([Ljava/lang/String;)
            if (ch == '(') {
                val match = JVM_ARRAY_CAST_REGEX.matchAt(source, i)
                if (match != null) {
                    val descriptor = match.groupValues[1]
                    val javaType = jvmArrayDescriptorToJavaType(descriptor)
                    if (javaType != null) {
                        out.append('(').append(javaType).append(')')
                        fixes.add("($descriptor) -> ($javaType)")
                        i = match.range.last + 1
                        continue
                    }
                }
            }

            out.append(ch)
            i++
        }

        return SanitizeResult(out.toString(), fixes)
    }

    internal fun jvmArrayDescriptorToJavaType(descriptor: String): String? {
        var dims = 0
        while (dims < descriptor.length && descriptor[dims] == '[') {
            dims++
        }
        if (dims == 0 || dims >= descriptor.length) return null

        val rest = descriptor.substring(dims)
        val baseType = when (rest) {
            "B" -> "byte"
            "C" -> "char"
            "D" -> "double"
            "F" -> "float"
            "I" -> "int"
            "J" -> "long"
            "S" -> "short"
            "Z" -> "boolean"
            else -> {
                if (rest.startsWith("L") && rest.endsWith(";") && rest.length > 2) {
                    val internal = rest.substring(1, rest.length - 1)
                    // Convert package slashes to dots, and inner-class '$' (when not anonymous numeric) to '.'
                    internal.replace('/', '.').replace(Regex("\\$(?=[A-Za-z_])"), ".")
                } else {
                    return null
                }
            }
        }
        return baseType + "[]".repeat(dims)
    }
}

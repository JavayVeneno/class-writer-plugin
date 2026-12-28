package com.classwriter.core.compile

data class SanitizeResult(
    val sanitizedSource: String,
    val fixesApplied: List<String>
)

/**
 * Automatically repairs deterministic, well-known syntax defects emitted by IntelliJ's Fernflower
 * decompiler while strictly ignoring string literals, character literals, and comments:
 * 1. Raw JVM array type descriptor casts: `([[B)` -> `(byte[][])`, `([Ljava/lang/String;)` -> `(java.lang.String[])`
 * 2. Invalid `(<nulltype>)` casts -> `(Object)`
 * 3. Fernflower-annotated synthetic bridge methods (`// $FF: bridge method` / `/* $FF: bridge method */`)
 *    which cause `name clash: ... have the same erasure` in javac (javac regenerates bridge methods automatically).
 */
object DecompiledSourceSanitizer {

    private val JVM_ARRAY_CAST_REGEX = Regex(
        """\(\s*(\[+(?:[BCDFIJSZ]|L[A-Za-z0-9_$/]+;))\s*\)"""
    )
    private val NULLTYPE_CAST_REGEX = Regex("""\(\s*<nulltype>\s*\)""")

    fun sanitize(source: String): SanitizeResult {
        val fixes = mutableListOf<String>()
        val pass1 = sanitizeCasts(source, fixes)
        val pass2 = stripFernflowerBridgeMethods(pass1, fixes)
        return SanitizeResult(pass2, fixes)
    }

    private fun sanitizeCasts(source: String, fixes: MutableList<String>): String {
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

            // 5. Check for Fernflower JVM array descriptor cast or (<nulltype>)
            if (ch == '(') {
                val nullMatch = NULLTYPE_CAST_REGEX.matchAt(source, i)
                if (nullMatch != null) {
                    out.append("(Object)")
                    fixes.add("(<nulltype>) -> (Object)")
                    i = nullMatch.range.last + 1
                    continue
                }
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

        return out.toString()
    }

    /**
     * Comments out methods explicitly marked by Fernflower as `$FF: bridge method` so javac
     * does not fail with `name clash: ... have the same erasure` (javac synthesizes bridges itself).
     */
    private fun stripFernflowerBridgeMethods(source: String, fixes: MutableList<String>): String {
        if (!source.contains("\$FF: bridge method")) return source
        val lines = source.lines().toMutableList()
        val lineBreak = if (source.contains("\r\n")) "\r\n" else "\n"
        var i = 0
        while (i < lines.size) {
            if (lines[i].contains("\$FF: bridge method")) {
                // Find the method block starting on the next non-comment/non-annotation line
                var mStart = i + 1
                while (mStart < lines.size) {
                    val t = lines[mStart].trim()
                    if (t.isEmpty() || t.startsWith("//") || t.startsWith("/*") || t.startsWith("*") || t.startsWith("@")) {
                        mStart++
                    } else {
                        break
                    }
                }
                val mEnd = findMethodBlockEnd(lines, mStart)
                if (mEnd != null && mEnd >= mStart) {
                    val sigPreview = lines[mStart].trim().take(60)
                    for (k in mStart..mEnd) {
                        lines[k] = "// [ClassWriter removed bridge] " + lines[k]
                    }
                    fixes.add("Removed Fernflower bridge method: $sigPreview")
                    i = mEnd + 1
                    continue
                }
            }
            i++
        }
        return lines.joinToString(lineBreak)
    }

    internal fun findMethodBlockEnd(lines: List<String>, startLine: Int): Int? {
        if (startLine !in lines.indices) return null
        var depth = 0
        var opened = false
        for (idx in startLine until lines.size) {
            val line = lines[idx]
            var j = 0
            while (j < line.length) {
                val c = line[j]
                if (c == '/' && j + 1 < line.length && line[j + 1] == '/') break
                if (c == '"') {
                    j++
                    while (j < line.length && line[j] != '"') {
                        if (line[j] == '\\' && j + 1 < line.length) j += 2 else j++
                    }
                } else if (c == '\'') {
                    j++
                    while (j < line.length && line[j] != '\'') {
                        if (line[j] == '\\' && j + 1 < line.length) j += 2 else j++
                    }
                } else if (c == '{') {
                    depth++
                    opened = true
                } else if (c == '}') {
                    depth--
                    if (opened && depth == 0) return idx
                }
                j++
            }
            if (!opened && line.trim().endsWith(";")) return idx
        }
        return null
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
                    internal.replace('/', '.').replace(Regex("\\$(?=[A-Za-z_])"), ".")
                } else {
                    return null
                }
            }
        }
        return baseType + "[]".repeat(dims)
    }
}

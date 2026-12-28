package com.classwriter.core.compile

data class GuidedFixResult(
    val fixedSource: String,
    val compiledSuccessfully: Boolean,
    val fixesApplied: List<String>,
    val iterationsRun: Int,
    val remainingErrorCount: Int,
    val finalCompileResult: CompileResult
)

/**
 * Compiler-guided iterative auto-fixer for Fernflower decompilation & generic type-erasure errors.
 *
 * Uses `javac` with the full classpath and English diagnostic locale to pinpoint exact failing
 * lines, columns, found types, and required types, then applies safe AST/token-aware repairs:
 * - Generic/erased incompatible type assignments, declarations, returns, lambdas, and arguments
 *   (inserting `(RequiredType)(Object)(expr)` when crossing parameterized/erased boundaries)
 * - Enhanced `for (T item : rawIterable)` loops where `Object cannot be converted to T`
 * - Method call argument list mismatches (`required: ...` vs `found: ...`)
 * - Wildcard / type-variable bound failures (`type argument Object is not within bounds`)
 * - Unmarked synthetic bridge method erasure name clashes
 * - Erroneous `@Override` annotations
 *
 * Includes automatic regression rollback: if any round fails to reduce error count or introduces
 * syntax errors, the round is rolled back cleanly so source code is never degraded.
 */
class CompilerGuidedSourceFixer(
    private val compiler: ExternalJavacCompiler = ExternalJavacCompiler()
) {

    fun fix(request: CompileRequest, maxIterations: Int = 6): GuidedFixResult {
        val allFixes = mutableListOf<String>()

        // Step 0: Fast static Fernflower sanitization first
        val staticRes = DecompiledSourceSanitizer.sanitize(request.sourceCode)
        var currentSource = staticRes.sanitizedSource
        allFixes.addAll(staticRes.fixesApplied)

        val probeBase = request.copy(forceEnglishLocale = true)
        var currentResult = compiler.compile(probeBase.copy(sourceCode = currentSource))
        if (currentResult.success) {
            return GuidedFixResult(
                fixedSource = currentSource,
                compiledSuccessfully = true,
                fixesApplied = allFixes,
                iterationsRun = 0,
                remainingErrorCount = 0,
                finalCompileResult = currentResult
            )
        }

        val seenSources = HashSet<String>().apply { add(currentSource) }
        var bestSource = currentSource
        var bestResult = currentResult
        var bestErrorCount = errorCount(currentResult)
        var iterations = 0

        while (iterations < maxIterations && !bestResult.success) {
            iterations++
            val roundFixes = mutableListOf<String>()
            val candidate = applyOnePass(bestSource, bestResult.diagnostics, roundFixes)
            if (candidate == bestSource || candidate in seenSources || roundFixes.isEmpty()) {
                break
            }
            seenSources.add(candidate)

            val nextResult = compiler.compile(probeBase.copy(sourceCode = candidate))
            val nextErrors = errorCount(nextResult)

            // Regression guard: keep only if compile succeeds or errors strictly decrease without new syntax corruption
            val introducedSyntaxError = hasSyntaxError(nextResult) && !hasSyntaxError(bestResult)
            if (nextResult.success || (!introducedSyntaxError && nextErrors < bestErrorCount)) {
                bestSource = candidate
                bestResult = nextResult
                bestErrorCount = nextErrors
                allFixes.addAll(roundFixes)
                if (bestResult.success) break
            } else {
                // Revert candidate round so we never make code worse
                break
            }
        }

        return GuidedFixResult(
            fixedSource = bestSource,
            compiledSuccessfully = bestResult.success,
            fixesApplied = allFixes,
            iterationsRun = iterations,
            remainingErrorCount = if (bestResult.success) 0 else bestErrorCount,
            finalCompileResult = bestResult
        )
    }

    private fun applyOnePass(
        source: String,
        diagnostics: List<CompilerDiagnostic>,
        fixes: MutableList<String>
    ): String {
        val lineBreak = if (source.contains("\r\n")) "\r\n" else "\n"
        val lines = source.lines().toMutableList()
        val modifiedLines = HashSet<Int>()

        // Process diagnostics in reverse line order so line-count edits never shift earlier line indices
        val errors = diagnostics
            .filter { it.severity == "ERROR" && it.line != null }
            .sortedWith(compareByDescending<CompilerDiagnostic> { it.line!! }.thenByDescending { it.column ?: 0 })

        for (diag in errors) {
            val lineIdx = (diag.line ?: continue) - 1
            if (lineIdx !in lines.indices || lineIdx in modifiedLines) continue

            val msg = diag.message
            val colIdx = ((diag.column ?: 1) - 1).coerceIn(0, lines[lineIdx].length)

            // 1. Erroneous @Override annotation
            if (msg.contains("method does not override or implement a method from a supertype", ignoreCase = true)) {
                val removed = removeOverrideAnnotation(lines, lineIdx)
                if (removed) {
                    modifiedLines.add(lineIdx)
                    fixes.add("Line ${diag.line}: removed invalid @Override")
                }
                continue
            }

            // 2. Synthetic bridge method erasure name clash
            if (msg.startsWith("name clash:", ignoreCase = true) && msg.contains("same erasure", ignoreCase = true)) {
                if (tryRemoveBridgeMethodAt(lines, lineIdx)) {
                    modifiedLines.add(lineIdx)
                    fixes.add("Line ${diag.line}: commented out duplicate bridge method ($msg)")
                }
                continue
            }

            // 3. Type argument out of bounds (e.g. `type argument Object is not within bounds of type-variable T`)
            val boundsMatch = TYPE_BOUNDS_REGEX.find(msg)
            if (boundsMatch != null) {
                val badArg = boundsMatch.groupValues[1].trim()
                val updated = replaceTypeArgWithWildcard(lines[lineIdx], colIdx, badArg)
                if (updated != null && updated != lines[lineIdx]) {
                    lines[lineIdx] = updated
                    modifiedLines.add(lineIdx)
                    fixes.add("Line ${diag.line}: widened out-of-bounds type argument <$badArg> -> <?>")
                }
                continue
            }

            // 4. Method cannot be applied to given types (multi-argument or overloaded mismatch)
            if (msg.contains("cannot be applied to given types", ignoreCase = true)) {
                val reqLine = diag.details.firstOrNull { it.startsWith("required:") }?.removePrefix("required:")?.trim()
                val foundLine = diag.details.firstOrNull { it.startsWith("found:") }?.removePrefix("found:")?.trim()
                if (reqLine != null && foundLine != null && reqLine != "no arguments") {
                    val reqTypes = splitTopLevel(reqLine, ',').map { it.trim() }
                    val foundTypes = splitTopLevel(foundLine, ',').map { it.trim() }
                    if (reqTypes.size == foundTypes.size && reqTypes.isNotEmpty()) {
                        val updated = fixMethodCallArguments(lines[lineIdx], colIdx, foundTypes, reqTypes)
                        if (updated != null && updated != lines[lineIdx]) {
                            lines[lineIdx] = updated
                            modifiedLines.add(lineIdx)
                            fixes.add("Line ${diag.line}: cast mismatched method arguments (${foundTypes.joinToString(",")} -> ${reqTypes.joinToString(",")})")
                        }
                    }
                }
                continue
            }

            // 5. Incompatible types: FOUND cannot be converted to REQUIRED (including lambda return & inference bounds)
            val convPair = extractFoundAndRequired(diag, lines, lineIdx)
            if (convPair != null) {
                val (foundType, requiredType) = convPair
                val updated = fixIncompatibleTypeOnLine(lines, lineIdx, colIdx, foundType, requiredType, diag)
                if (updated != null && updated != lines[lineIdx]) {
                    lines[lineIdx] = updated
                    modifiedLines.add(lineIdx)
                    fixes.add("Line ${diag.line}: fixed erased type ($foundType -> $requiredType)")
                }
                continue
            }

            // 6. Overloaded `no suitable method found` with single unambiguous castable candidate
            if (msg.startsWith("no suitable method found for ", ignoreCase = true)) {
                val mismatchDetails = diag.details.mapNotNull { INCOMPATIBLE_INNER_REGEX.find(it) }
                if (mismatchDetails.size == 1) {
                    val foundType = mismatchDetails[0].groupValues[1].trim()
                    val requiredType = mismatchDetails[0].groupValues[2].trim()
                    val updated = fixSingleArgMethodCall(lines[lineIdx], colIdx, foundType, requiredType)
                    if (updated != null && updated != lines[lineIdx]) {
                        lines[lineIdx] = updated
                        modifiedLines.add(lineIdx)
                        fixes.add("Line ${diag.line}: disambiguated overloaded call ($foundType -> $requiredType)")
                    }
                }
            }
        }

        return lines.joinToString(lineBreak)
    }

    private fun extractFoundAndRequired(
        diag: CompilerDiagnostic,
        lines: List<String>,
        lineIdx: Int
    ): Pair<String, String>? {
        val m1 = INCOMPATIBLE_MAIN_REGEX.find(diag.message)
        if (m1 != null) {
            return m1.groupValues[1].trim() to m1.groupValues[2].trim()
        }
        // Bad return type in lambda expression: detail line holds "FOUND cannot be converted to REQUIRED"
        if (diag.message.contains("incompatible types", ignoreCase = true) ||
            diag.message.contains("cannot infer type arguments", ignoreCase = true)
        ) {
            for (d in diag.details) {
                val m2 = INCOMPATIBLE_INNER_REGEX.find(d)
                if (m2 != null) {
                    return m2.groupValues[1].trim() to m2.groupValues[2].trim()
                }
            }
            // Inference variable bounds (e.g. `List<String> x = rawList.stream().collect(Collectors.toList());`):
            // The inference constraint `T` is often an inner element type (e.g. `String`), NOT the outer target type (`List<String>`).
            // Prefer the actual LHS declared type or enclosing method return type!
            val isInferenceError = diag.message.contains("inference variable", ignoreCase = true) ||
                diag.message.contains("inferred type does not conform", ignoreCase = true) ||
                diag.message.contains("cannot infer type arguments", ignoreCase = true)
            if (isInferenceError) {
                val line = lines[lineIdx]
                val declaredLhs = extractDeclaredLocalVarType(line)
                if (declaredLhs != null && isValidCastTarget(declaredLhs)) {
                    // Use non-Object sentinel so buildSafeCast routes through `(Object)` to break target-type inference!
                    return "<inferred>" to declaredLhs
                }
                if (RETURN_STMT_REGEX.containsMatchIn(line)) {
                    val methodRet = findEnclosingMethodReturnType(lines, lineIdx)
                    if (methodRet != null && isValidCastTarget(methodRet)) {
                        return "<inferred>" to methodRet
                    }
                }
                val eqLine = diag.details.firstOrNull { it.startsWith("equality constraints:") }
                    ?.removePrefix("equality constraints:")?.trim()
                if (!eqLine.isNullOrBlank()) {
                    val target = eqLine.substringBefore(',').trim()
                    if (target.isNotEmpty()) {
                        return "<inferred>" to target
                    }
                }
            }
        }
        return null
    }

    /**
     * Extracts the declared type from a local variable declaration line like:
     * `    final List<String> collected = ...;` -> `List<String>`
     * `    Map<String, List<User>> map = ...;` -> `Map<String, List<User>>`
     */
    internal fun extractDeclaredLocalVarType(line: String): String? {
        val eqIdx = findTopLevelAssignmentEquals(line)
        if (eqIdx <= 0) return null
        var lhs = line.substring(0, eqIdx).trim()
        if (lhs.startsWith("final ")) lhs = lhs.removePrefix("final ").trim()
        // Reject plain reassignment like `this.x = ...`, `arr[0] = ...`, or bare `x = ...`
        val lastSpace = findLastWhitespaceOutsideGenerics(lhs)
        if (lastSpace <= 0) return null
        val varName = lhs.substring(lastSpace + 1).trim()
        if (varName.isEmpty() || !varName.first().isJavaIdentifierStart() || !varName.all { it.isJavaIdentifierPart() }) {
            return null
        }
        val typePart = lhs.substring(0, lastSpace).trim()
        if (typePart.isEmpty() || typePart == "return" || typePart == "var") return null
        return typePart
    }

    /**
     * Scans upward from [fromLineIdx] to find the enclosing method's return type (for `return <expr>;` inference errors).
     */
    internal fun findEnclosingMethodReturnType(lines: List<String>, fromLineIdx: Int): String? {
        var braceBalance = 0
        for (i in fromLineIdx downTo 0) {
            val l = lines[i]
            for (c in l.reversed()) {
                when (c) {
                    '}' -> braceBalance++
                    '{' -> braceBalance--
                }
            }
            if (braceBalance < 0) {
                val trimmed = l.trim()
                val parenIdx = trimmed.indexOf('(')
                if (parenIdx > 0) {
                    val beforeParen = trimmed.substring(0, parenIdx).trim()
                    // Exclude control statements or class/constructor headers
                    if (beforeParen.startsWith("if") || beforeParen.startsWith("for") ||
                        beforeParen.startsWith("while") || beforeParen.startsWith("switch") ||
                        beforeParen.startsWith("catch") || beforeParen.startsWith("synchronized")
                    ) {
                        braceBalance = 0
                        continue
                    }
                    // Strip modifiers & optional method type parameters `<T extends ...>`
                    val cleaned = stripMethodModifiersAndTypeParams(beforeParen)
                    val lastSpace = findLastWhitespaceOutsideGenerics(cleaned)
                    if (lastSpace > 0) {
                        val retType = cleaned.substring(0, lastSpace).trim()
                        if (retType.isNotEmpty() && retType != "void" && retType != "class" && retType != "interface") {
                            return retType
                        }
                    }
                }
                braceBalance = 0
            }
        }
        return null
    }

    private fun stripMethodModifiersAndTypeParams(sig: String): String {
        var s = sig.trim()
        val modifiers = setOf("public", "protected", "private", "static", "final", "abstract", "synchronized", "native", "default", "strictfp")
        while (true) {
            // Skip annotations like @SuppressWarnings("unchecked")
            if (s.startsWith("@")) {
                var k = 1
                while (k < s.length && (s[k].isJavaIdentifierPart() || s[k] == '.')) k++
                if (k < s.length && s[k] == '(') {
                    val close = findMatchingParen(s, k)
                    if (close > k) k = close + 1
                }
                s = s.substring(k).trimStart()
                continue
            }
            // Skip generic method type params `<T, R extends Foo>`
            if (s.startsWith("<")) {
                var depth = 0
                var k = 0
                while (k < s.length) {
                    if (s[k] == '<') depth++ else if (s[k] == '>') {
                        depth--
                        if (depth == 0) {
                            k++
                            break
                        }
                    }
                    k++
                }
                s = s.substring(k).trimStart()
                continue
            }
            val spaceIdx = s.indexOfFirst { it.isWhitespace() }
            if (spaceIdx > 0) {
                val word = s.substring(0, spaceIdx)
                if (word in modifiers) {
                    s = s.substring(spaceIdx + 1).trimStart()
                    continue
                }
            }
            break
        }
        return s
    }

    private fun findLastWhitespaceOutsideGenerics(text: String): Int {
        var aDepth = 0
        var lastSpace = -1
        for (i in text.indices) {
            when (text[i]) {
                '<' -> aDepth++
                '>' -> if (aDepth > 0) aDepth--
                else -> if (text[i].isWhitespace() && aDepth == 0) lastSpace = i
            }
        }
        return lastSpace
    }

    private fun fixIncompatibleTypeOnLine(
        lines: List<String>,
        lineIdx: Int,
        colIdx: Int,
        foundType: String,
        requiredType: String,
        diag: CompilerDiagnostic
    ): String? {
        val line = lines[lineIdx]
        if (!isValidCastTarget(requiredType)) return null

        // Case A: Enhanced for-each loop `for (Type var : iterableExpr)`
        val forEachFixed = tryFixForEachLine(line, requiredType)
        if (forEachFixed != null) return forEachFixed

        // Case B: Bad return type inside single-line lambda `... -> expr`
        if (diag.message.contains("lambda expression", ignoreCase = true)) {
            val arrowIdx = line.lastIndexOf("->", colIdx.coerceAtMost(line.length - 1))
            if (arrowIdx >= 0) {
                val exprStart = skipWhitespace(line, arrowIdx + 2)
                val exprEnd = findExpressionEnd(line, exprStart)
                if (exprEnd > exprStart) {
                    val expr = line.substring(exprStart, exprEnd).trim()
                    if (!expr.startsWith("{")) {
                        val replacement = buildSafeCast(requiredType, foundType, expr) ?: return null
                        return line.substring(0, exprStart) + replacement + line.substring(exprEnd)
                    }
                }
            }
        }

        // Case C: Existing direct cast `(<SomeType>) expr` failing due to generic invariance (e.g. `(List<String>) objList`)
        val existingCastFixed = tryInsertObjectBridgeIntoExistingCast(line, colIdx, requiredType)
        if (existingCastFixed != null) return existingCastFixed

        // Case D: Caret points inside a method/constructor argument list `foo(a, badArg, b)`
        val enclosingArg = findEnclosingCallArgument(line, colIdx)
        if (enclosingArg != null) {
            val (argStart, argEnd, callStart) = enclosingArg
            val argText = line.substring(argStart, argEnd).trim()
            val caretChar = line.getOrNull(colIdx)
            // If caret is on the opening '(' of the call itself, the RETURN value of the call is what failed, not an arg!
            if (caretChar != '(' && argStart <= colIdx && colIdx <= argEnd && argText.isNotEmpty()) {
                val trimmedStart = skipWhitespace(line, argStart)
                val trimmedEnd = trimTrailingWhitespace(line, argEnd)
                val replacement = buildSafeCast(requiredType, foundType, line.substring(trimmedStart, trimmedEnd))
                    ?: return null
                return line.substring(0, trimmedStart) + replacement + line.substring(trimmedEnd)
            }
            // If caret is on '(' of the call (e.g. `User u = helper.load(id);`), fall through to RHS/return wrapping
            // unless nested inside another call, in which case wrap from callStart to closing ')'.
            if (caretChar == '(' && callStart >= 0) {
                val callEnd = findMatchingParen(line, colIdx)
                if (callEnd > colIdx) {
                    val callExpr = line.substring(callStart, callEnd + 1)
                    val replacement = buildSafeCast(requiredType, foundType, callExpr) ?: return null
                    return line.substring(0, callStart) + replacement + line.substring(callEnd + 1)
                }
            }
        }

        // Case E: `return <expr>;` statement
        val returnMatch = RETURN_STMT_REGEX.find(line)
        if (returnMatch != null) {
            val exprStart = returnMatch.range.last + 1
            val semiIdx = findStatementSemicolon(line, exprStart)
            if (semiIdx > exprStart) {
                val expr = line.substring(exprStart, semiIdx).trim()
                if (expr.isNotEmpty()) {
                    val methodRet = findEnclosingMethodReturnType(lines, lineIdx)
                    val effectiveTarget = if (methodRet != null && isValidCastTarget(methodRet) &&
                        castMatchesType(methodRet, requiredType)
                    ) {
                        methodRet
                    } else {
                        requiredType
                    }
                    val replacement = buildSafeCast(effectiveTarget, foundType, expr) ?: return null
                    return line.substring(0, exprStart) + replacement + line.substring(semiIdx)
                }
            }
        }

        // Case F: Local variable declaration / assignment (`lhs = rhs;`)
        val eqIdx = findTopLevelAssignmentEquals(line)
        if (eqIdx >= 0) {
            val rhsStart = skipWhitespace(line, eqIdx + 1)
            val semiIdx = findStatementSemicolon(line, rhsStart)
            if (semiIdx > rhsStart) {
                val rhs = line.substring(rhsStart, semiIdx).trim()
                if (rhs.isNotEmpty()) {
                    // Prefer the exact in-scope LHS declared type (e.g. `Map.Entry<K, V>`) over javac's shortened `Entry<K, V>`
                    val declaredLhs = extractDeclaredLocalVarType(line)
                    val effectiveTarget = if (declaredLhs != null && isValidCastTarget(declaredLhs) &&
                        castMatchesType(declaredLhs, requiredType)
                    ) {
                        declaredLhs
                    } else {
                        requiredType
                    }
                    val replacement = buildSafeCast(effectiveTarget, foundType, rhs) ?: return null
                    return line.substring(0, rhsStart) + replacement + line.substring(semiIdx)
                }
            }
        }

        // Case G: Fallback — wrap single expression starting at colIdx
        val exprEnd = findExpressionEnd(line, colIdx)
        if (exprEnd > colIdx) {
            val expr = line.substring(colIdx, exprEnd).trim()
            if (expr.isNotEmpty()) {
                val replacement = buildSafeCast(requiredType, foundType, expr) ?: return null
                return line.substring(0, colIdx) + replacement + line.substring(exprEnd)
            }
        }
        return null
    }

    private fun tryFixForEachLine(line: String, requiredElementType: String): String? {
        val m = FOR_EACH_PREFIX_REGEX.find(line) ?: return null
        val parenOpen = line.indexOf('(', m.range.first)
        if (parenOpen < 0) return null
        val parenClose = findMatchingParen(line, parenOpen)
        if (parenClose <= parenOpen) return null
        val header = line.substring(parenOpen + 1, parenClose)
        val colonIdx = findTopLevelChar(header, ':')
        if (colonIdx < 0) return null
        val iterableExpr = header.substring(colonIdx + 1).trim()
        if (iterableExpr.isEmpty() || iterableExpr.startsWith("((Iterable<")) return null

        // Prefer the exact in-scope element type written in the `for (<Type> <var> : ...)` header
        // (avoids javac shortening nested types like `Map.Entry<K, V>` to unimported `Entry<K, V>`!)
        val lhsHeader = header.substring(0, colonIdx).trim().removePrefix("final ").trim()
        val lastSpace = findLastWhitespaceOutsideGenerics(lhsHeader)
        val declaredElemType = if (lastSpace > 0) lhsHeader.substring(0, lastSpace).trim() else null
        val effectiveElemType = if (!declaredElemType.isNullOrBlank() && declaredElemType != "var") {
            declaredElemType
        } else {
            requiredElementType
        }

        val boxedElem = boxIfPrimitive(effectiveElemType)
        val newHeader = header.substring(0, colonIdx + 1) + " ((Iterable<$boxedElem>)(Object)($iterableExpr))"
        return line.substring(0, parenOpen + 1) + newHeader + line.substring(parenClose)
    }

    private fun tryInsertObjectBridgeIntoExistingCast(line: String, colIdx: Int, requiredType: String): String? {
        // Case 1: Caret points directly at '(' of `(RequiredType) expr`
        if (colIdx in line.indices && line[colIdx] == '(') {
            val closeParen = findMatchingParen(line, colIdx)
            if (closeParen > colIdx) {
                val castText = line.substring(colIdx + 1, closeParen).trim()
                if (castMatchesType(castText, requiredType)) {
                    val exprStart = skipWhitespace(line, closeParen + 1)
                    val exprEnd = findExpressionEnd(line, exprStart)
                    if (exprEnd > exprStart) {
                        val expr = line.substring(exprStart, exprEnd).trim()
                        if (!expr.startsWith("(Object)")) {
                            return line.substring(0, exprStart) + "(Object)($expr)" + line.substring(exprEnd)
                        }
                    }
                }
            }
        }

        if (colIdx <= 2) return null
        // Case 2: Caret points at `expr` right after `(RequiredType) `
        var endParen = colIdx - 1
        while (endParen >= 0 && line[endParen].isWhitespace()) endParen--
        if (endParen < 0 || line[endParen] != ')') return null
        val openParen = findMatchingParenBackward(line, endParen)
        if (openParen < 0) return null
        val castText = line.substring(openParen + 1, endParen).trim()
        if (!castMatchesType(castText, requiredType)) return null

        val exprStart = skipWhitespace(line, endParen + 1)
        val exprEnd = findExpressionEnd(line, exprStart)
        if (exprEnd <= exprStart) return null
        val expr = line.substring(exprStart, exprEnd).trim()
        if (expr.startsWith("(Object)")) return null
        return line.substring(0, exprStart) + "(Object)($expr)" + line.substring(exprEnd)
    }

    private fun castMatchesType(castText: String, requiredType: String): Boolean {
        if (castText.isEmpty() || castText == "Object" || castText == "java.lang.Object") return false
        val shortReq = requiredType.substringAfterLast('.')
        val shortCast = castText.substringAfterLast('.')
        return castText == requiredType ||
            shortCast == shortReq ||
            castText.substringBefore('<') == requiredType.substringBefore('<') ||
            shortCast.substringBefore('<') == shortReq.substringBefore('<')
    }

    private fun fixMethodCallArguments(
        line: String,
        colIdx: Int,
        foundTypes: List<String>,
        requiredTypes: List<String>
    ): String? {
        val openParen = line.indexOf('(', colIdx.coerceAtMost(line.length))
        if (openParen < 0) return null
        val closeParen = findMatchingParen(line, openParen)
        if (closeParen <= openParen) return null
        val argsRaw = line.substring(openParen + 1, closeParen)
        val args = splitTopLevel(argsRaw, ',')
        if (args.size != requiredTypes.size) return null

        var changed = false
        val newArgs = args.mapIndexed { idx, rawArg ->
            val f = foundTypes[idx]
            val r = requiredTypes[idx]
            if (f != r && !isBoxingCompatible(f, r) && isValidCastTarget(r)) {
                val trimmed = rawArg.trim()
                val cast = buildSafeCast(r, f, trimmed)
                if (cast != null) {
                    changed = true
                    cast
                } else {
                    rawArg
                }
            } else {
                rawArg
            }
        }
        if (!changed) return null
        return line.substring(0, openParen + 1) + newArgs.joinToString(", ") + line.substring(closeParen)
    }

    private fun fixSingleArgMethodCall(
        line: String,
        colIdx: Int,
        foundType: String,
        requiredType: String
    ): String? {
        if (!isValidCastTarget(requiredType)) return null
        val openParen = line.indexOf('(', colIdx.coerceAtMost(line.length))
        if (openParen < 0) return null
        val closeParen = findMatchingParen(line, openParen)
        if (closeParen <= openParen) return null
        val argsRaw = line.substring(openParen + 1, closeParen)
        val args = splitTopLevel(argsRaw, ',')
        if (args.size != 1) return null
        val cast = buildSafeCast(requiredType, foundType, args[0].trim()) ?: return null
        return line.substring(0, openParen + 1) + cast + line.substring(closeParen)
    }

    private fun replaceTypeArgWithWildcard(line: String, colIdx: Int, badArg: String): String? {
        val shortBad = badArg.substringAfterLast('.')
        val candidates = listOf("<$badArg>", "<$shortBad>")
        for (pattern in candidates) {
            val idx = line.indexOf(pattern, (colIdx - 20).coerceAtLeast(0))
            if (idx >= 0) {
                return line.substring(0, idx) + "<?>" + line.substring(idx + pattern.length)
            }
        }
        return null
    }

    private fun removeOverrideAnnotation(lines: MutableList<String>, lineIdx: Int): Boolean {
        for (candidate in listOf(lineIdx, lineIdx - 1)) {
            if (candidate in lines.indices && lines[candidate].contains("@Override")) {
                lines[candidate] = lines[candidate].replace("@Override", "")
                return true
            }
        }
        return false
    }

    private fun tryRemoveBridgeMethodAt(lines: MutableList<String>, lineIdx: Int): Boolean {
        val endIdx = DecompiledSourceSanitizer.findMethodBlockEnd(lines, lineIdx) ?: return false
        val bodyText = lines.subList(lineIdx, endIdx + 1).joinToString("\n")
        // Safety check: only auto-comment short delegating bridge methods (e.g. <= 6 lines calling `this.<name>(...)`)
        if (endIdx - lineIdx > 6) return false
        val looksLikeBridge = bodyText.contains("this.") ||
            bodyText.contains("\$FF: bridge") ||
            bodyText.contains("\$FF: synthetic")
        if (!looksLikeBridge) return false
        for (k in lineIdx..endIdx) {
            lines[k] = "// [ClassWriter removed erasure-clash bridge] " + lines[k]
        }
        return true
    }

    internal fun buildSafeCast(requiredType: String, foundType: String, expr: String): String? {
        val req = normalizeType(requiredType) ?: return null
        val found = foundType.trim()
        val cleanExpr = expr.trim()
        if (cleanExpr.isEmpty()) return null

        val reqIsPrimitive = req in PRIMITIVE_TO_BOXED
        val foundIsPrimitive = found in PRIMITIVE_TO_BOXED

        return when {
            reqIsPrimitive && foundIsPrimitive -> "(($req)($cleanExpr))"
            reqIsPrimitive && !foundIsPrimitive -> when (req) {
                "boolean" -> "((Boolean)(Object)($cleanExpr)).booleanValue()"
                "char" -> "((Character)(Object)($cleanExpr)).charValue()"
                else -> "((Number)(Object)($cleanExpr)).${req}Value()"
            }
            !reqIsPrimitive && foundIsPrimitive -> {
                val boxed = PRIMITIVE_TO_BOXED[found] ?: return "(($req)(Object)($cleanExpr))"
                "(($req)(Object)($boxed.valueOf($cleanExpr)))"
            }
            found == "Object" || found == "java.lang.Object" -> "(($req)($cleanExpr))"
            else -> "(($req)(Object)($cleanExpr))"
        }
    }

    internal fun isValidCastTarget(type: String): Boolean = normalizeType(type) != null

    private fun normalizeType(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        if (t == "void" || t == "<nulltype>" || t == "<any>") return null
        if (t.contains("CAP#") || t.contains("capture#") || t.contains("INT#") || t.contains("anonymous ")) return null
        if (t.contains("? ") || t == "?") return null
        // Reject compiler prose accidentally captured
        if (t.contains(" because ") || t.contains(" where ")) return null
        return t
    }

    private fun boxIfPrimitive(type: String): String = PRIMITIVE_TO_BOXED[type.trim()] ?: type.trim()

    private fun isBoxingCompatible(found: String, required: String): Boolean {
        val f = found.trim().removePrefix("java.lang.")
        val r = required.trim().removePrefix("java.lang.")
        if (f == r) return true
        return PRIMITIVE_TO_BOXED[f] == r || PRIMITIVE_TO_BOXED[r] == f
    }

    private fun errorCount(result: CompileResult): Int =
        result.diagnostics.count { it.severity == "ERROR" }.let { count ->
            if (count == 0 && !result.success) 1 else count
        }

    private fun hasSyntaxError(result: CompileResult): Boolean =
        result.diagnostics.any { d ->
            val m = d.message.lowercase()
            m.contains("expected") || m.contains("illegal start") || m.contains("not a statement") ||
                m.contains("reached end of file") || m.contains("unclosed")
        }

    // ---- Lightweight balanced Java token helpers ----

    /**
     * If [colIdx] lies inside an argument of a method/constructor call on [line], returns
     * Triple(argStart, argEnd, callExpressionStart).
     */
    private fun findEnclosingCallArgument(line: String, colIdx: Int): Triple<Int, Int, Int>? {
        val parenStack = ArrayDeque<Int>()
        var inStr = false
        var inChar = false
        var i = 0
        while (i < colIdx && i < line.length) {
            val c = line[i]
            when {
                inStr -> if (c == '\\') i++ else if (c == '"') inStr = false
                inChar -> if (c == '\\') i++ else if (c == '\'') inChar = false
                c == '"' -> inStr = true
                c == '\'' -> inChar = true
                c == '(' -> parenStack.addLast(i)
                c == ')' -> if (parenStack.isNotEmpty()) parenStack.removeLast()
            }
            i++
        }
        // Check if colIdx itself is '(' of a call
        val openParen = if (colIdx < line.length && line[colIdx] == '(') {
            colIdx
        } else {
            parenStack.lastOrNull() ?: return null
        }

        // Verify the '(' is a method/constructor call (preceded by an identifier char, NOT keyword like if/for/while/return)
        var before = openParen - 1
        while (before >= 0 && line[before].isWhitespace()) before--
        if (before < 0 || !(line[before].isJavaIdentifierPart())) return null
        var identStart = before
        while (identStart > 0 && line[identStart - 1].isJavaIdentifierPart()) identStart--
        val ident = line.substring(identStart, before + 1)
        if (ident in NON_CALL_KEYWORDS) return null

        val closeParen = findMatchingParen(line, openParen)
        if (closeParen <= openParen) return null

        // Walk backward from identStart to find full receiver chain (e.g. `this.service.find`)
        val callStart = findReceiverChainStart(line, identStart)

        if (colIdx == openParen) {
            return Triple(openParen + 1, closeParen, callStart)
        }

        // Find the specific argument slice containing colIdx
        val inner = line.substring(openParen + 1, closeParen)
        var segStart = 0
        var pDepth = 0
        var bDepth = 0
        var aDepth = 0
        inStr = false
        inChar = false
        var k = 0
        while (k < inner.length) {
            val c = inner[k]
            when {
                inStr -> if (c == '\\') k++ else if (c == '"') inStr = false
                inChar -> if (c == '\\') k++ else if (c == '\'') inChar = false
                c == '"' -> inStr = true
                c == '\'' -> inChar = true
                c == '(' -> pDepth++
                c == ')' -> if (pDepth > 0) pDepth--
                c == '[' -> bDepth++
                c == ']' -> if (bDepth > 0) bDepth--
                c == '<' -> aDepth++
                c == '>' -> if (aDepth > 0) aDepth--
                c == ',' && pDepth == 0 && bDepth == 0 && aDepth == 0 -> {
                    val absStart = openParen + 1 + segStart
                    val absEnd = openParen + 1 + k
                    if (colIdx in absStart..absEnd) return Triple(absStart, absEnd, callStart)
                    segStart = k + 1
                }
            }
            k++
        }
        return Triple(openParen + 1 + segStart, closeParen, callStart)
    }

    private fun findReceiverChainStart(line: String, identStart: Int): Int {
        var pos = identStart
        while (pos > 0) {
            var prev = pos - 1
            while (prev >= 0 && line[prev].isWhitespace()) prev--
            if (prev >= 0 && line[prev] == '.') {
                var tok = prev - 1
                while (tok >= 0 && line[tok].isWhitespace()) tok--
                if (tok >= 0 && line[tok] == ')') {
                    val open = findMatchingParenBackward(line, tok)
                    if (open < 0) break
                    tok = open - 1
                    while (tok >= 0 && line[tok].isWhitespace()) tok--
                }
                while (tok >= 0 && (line[tok].isJavaIdentifierPart() || line[tok] == ']')) {
                    if (line[tok] == ']') {
                        val openB = findMatchingCharBackward(line, tok, '[', ']')
                        if (openB < 0) break
                        tok = openB - 1
                    } else {
                        tok--
                    }
                }
                pos = tok + 1
            } else {
                break
            }
        }
        return pos
    }

    private fun findMatchingParen(line: String, openIdx: Int): Int {
        var depth = 0
        var inStr = false
        var inChar = false
        var i = openIdx
        while (i < line.length) {
            val c = line[i]
            when {
                inStr -> if (c == '\\') i++ else if (c == '"') inStr = false
                inChar -> if (c == '\\') i++ else if (c == '\'') inChar = false
                c == '"' -> inStr = true
                c == '\'' -> inChar = true
                c == '(' -> depth++
                c == ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    private fun findMatchingParenBackward(line: String, closeIdx: Int): Int =
        findMatchingCharBackward(line, closeIdx, '(', ')')

    private fun findMatchingCharBackward(line: String, closeIdx: Int, openCh: Char, closeCh: Char): Int {
        var depth = 0
        var i = closeIdx
        while (i >= 0) {
            when (line[i]) {
                closeCh -> depth++
                openCh -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i--
        }
        return -1
    }

    private fun findTopLevelAssignmentEquals(line: String): Int {
        var pDepth = 0
        var bDepth = 0
        var inStr = false
        var inChar = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                inStr -> if (c == '\\') i++ else if (c == '"') inStr = false
                inChar -> if (c == '\\') i++ else if (c == '\'') inChar = false
                c == '"' -> inStr = true
                c == '\'' -> inChar = true
                c == '(' -> pDepth++
                c == ')' -> if (pDepth > 0) pDepth--
                c == '[' -> bDepth++
                c == ']' -> if (bDepth > 0) bDepth--
                c == '=' && pDepth == 0 && bDepth == 0 -> {
                    val prev = line.getOrNull(i - 1)
                    val next = line.getOrNull(i + 1)
                    if (prev !in setOf('=', '!', '<', '>', '+', '-', '*', '/', '%', '&', '|', '^') && next != '=') {
                        return i
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun findStatementSemicolon(line: String, startIdx: Int): Int {
        var inStr = false
        var inChar = false
        var i = startIdx
        while (i < line.length) {
            val c = line[i]
            when {
                inStr -> if (c == '\\') i++ else if (c == '"') inStr = false
                inChar -> if (c == '\\') i++ else if (c == '\'') inChar = false
                c == '"' -> inStr = true
                c == '\'' -> inChar = true
                c == ';' -> return i
            }
            i++
        }
        return -1
    }

    private fun findExpressionEnd(line: String, startIdx: Int): Int {
        var pDepth = 0
        var bDepth = 0
        var inStr = false
        var inChar = false
        var i = startIdx
        while (i < line.length) {
            val c = line[i]
            when {
                inStr -> if (c == '\\') i++ else if (c == '"') inStr = false
                inChar -> if (c == '\\') i++ else if (c == '\'') inChar = false
                c == '"' -> inStr = true
                c == '\'' -> inChar = true
                c == '(' -> pDepth++
                c == ')' -> {
                    if (pDepth == 0) return i
                    pDepth--
                }
                c == '[' -> bDepth++
                c == ']' -> {
                    if (bDepth == 0) return i
                    bDepth--
                }
                (c == ';' || c == ',') && pDepth == 0 && bDepth == 0 -> return i
            }
            i++
        }
        return line.length
    }

    private fun findTopLevelChar(text: String, target: Char): Int {
        var pDepth = 0
        var aDepth = 0
        var inStr = false
        var inChar = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                inStr -> if (c == '\\') i++ else if (c == '"') inStr = false
                inChar -> if (c == '\\') i++ else if (c == '\'') inChar = false
                c == '"' -> inStr = true
                c == '\'' -> inChar = true
                c == '(' -> pDepth++
                c == ')' -> if (pDepth > 0) pDepth--
                c == '<' -> aDepth++
                c == '>' -> if (aDepth > 0) aDepth--
                c == target && pDepth == 0 && aDepth == 0 -> return i
            }
            i++
        }
        return -1
    }

    internal fun splitTopLevel(text: String, delimiter: Char): List<String> {
        val result = mutableListOf<String>()
        var pDepth = 0
        var bDepth = 0
        var aDepth = 0
        var inStr = false
        var inChar = false
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                inStr -> if (c == '\\') i++ else if (c == '"') inStr = false
                inChar -> if (c == '\\') i++ else if (c == '\'') inChar = false
                c == '"' -> inStr = true
                c == '\'' -> inChar = true
                c == '(' -> pDepth++
                c == ')' -> if (pDepth > 0) pDepth--
                c == '[' -> bDepth++
                c == ']' -> if (bDepth > 0) bDepth--
                c == '<' -> aDepth++
                c == '>' -> if (aDepth > 0) aDepth--
                c == delimiter && pDepth == 0 && bDepth == 0 && aDepth == 0 -> {
                    result.add(text.substring(start, i))
                    start = i + 1
                }
            }
            i++
        }
        if (start <= text.length) {
            result.add(text.substring(start))
        }
        return result
    }

    private fun skipWhitespace(line: String, start: Int): Int {
        var i = start
        while (i < line.length && line[i].isWhitespace()) i++
        return i
    }

    private fun trimTrailingWhitespace(line: String, end: Int): Int {
        var i = end
        while (i > 0 && line[i - 1].isWhitespace()) i--
        return i
    }

    companion object {
        private val INCOMPATIBLE_MAIN_REGEX = Regex(
            """^incompatible types:\s+(.+?)\s+cannot be converted to\s+(.+)$"""
        )
        private val INCOMPATIBLE_INNER_REGEX = Regex(
            """(?:argument mismatch;\s*)?(.+?)\s+cannot be converted to\s+(.+)$"""
        )
        private val TYPE_BOUNDS_REGEX = Regex(
            """^type argument\s+(.+?)\s+is not within bounds of type-variable\s+(.+)$"""
        )
        private val FOR_EACH_PREFIX_REGEX = Regex("""\bfor\s*\(""")
        private val RETURN_STMT_REGEX = Regex("""\breturn\s+""")

        private val NON_CALL_KEYWORDS = setOf(
            "if", "for", "while", "switch", "catch", "synchronized", "return", "throw", "assert", "new"
        )

        private val PRIMITIVE_TO_BOXED = mapOf(
            "boolean" to "Boolean",
            "byte" to "Byte",
            "short" to "Short",
            "char" to "Character",
            "int" to "Integer",
            "long" to "Long",
            "float" to "Float",
            "double" to "Double"
        )
    }
}

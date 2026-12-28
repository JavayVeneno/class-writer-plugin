package com.classwriter.core.compile

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CompilerGuidedSourceFixerTest {

    private val compiler = ExternalJavacCompiler()
    private val fixer = CompilerGuidedSourceFixer(compiler)

    @Test
    fun `fixes parameterized generic erasure mismatches in assignments, direct casts, returns, and method args`() {
        val decompiledBroken = """
            package com.example.erasure;

            import java.util.*;

            public class GenericErasureDemo {
                private void consumeUsers(List<String> users) {}
                private void consumePair(Long id, Map<String, Integer> scores) {}

                public List<String> run(List<Object> erasedList, Map<Object, Object> erasedMap) {
                    // 1. Parameterized assignment mismatch: List<Object> -> List<String>
                    List<String> directAssign = erasedList;

                    // 2. Direct invalid parameterized cast emitted by Fernflower: (List<String>) List<Object>
                    List<String> invalidCast = (List<String>) erasedList;

                    // 3. Single-arg method call argument mismatch
                    consumeUsers(erasedList);

                    // 4. Multi-arg method call argument mismatch
                    consumePair(1L, erasedMap);

                    // 5. Return statement erasure mismatch
                    return erasedList;
                }
            }
        """.trimIndent()

        // Confirm it genuinely fails before auto-fix
        val before = compiler.compile(
            CompileRequest(
                sourceCode = decompiledBroken,
                classFqn = "com.example.erasure.GenericErasureDemo",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )
        assertFalse(before.success, "Expected broken decompiled generic code to fail before auto-fix")

        // Run compiler-guided auto-fixer
        val result = fixer.fix(
            CompileRequest(
                sourceCode = decompiledBroken,
                classFqn = "com.example.erasure.GenericErasureDemo",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )

        assertTrue(
            result.compiledSuccessfully,
            "Auto-fixer should resolve all generic erasure errors! Remaining:\n${result.finalCompileResult.rawOutput}\nFixed source:\n${result.fixedSource}"
        )
        assertEquals(0, result.remainingErrorCount)
        assertTrue(result.fixesApplied.size >= 5, "Expected at least 5 fixes applied, got: ${result.fixesApplied}")
    }

    @Test
    fun `fixes raw for-each iterable, Object to concrete type, primitive unboxing, and wildcard capture`() {
        val decompiledBroken = """
            package com.example.erasure;

            import java.util.*;

            public class RawAndWildcardDemo {
                public int summarize(List rawList, Map rawMap, List<?> wildcardList) {
                    int total = 0;
                    // 1. Raw for-each: Object cannot be converted to String
                    for (String item : rawList) {
                        total += item.length();
                    }
                    // 2. Object from raw map assigned to String
                    String name = rawMap.get("name");
                    total += name.length();

                    // 3. Object from raw map assigned to primitive int
                    int count = rawMap.get("count");
                    total += count;

                    // 4. Wildcard capture CAP#1 assigned to String
                    String first = wildcardList.get(0);
                    total += first.length();

                    return total;
                }
            }
        """.trimIndent()

        val result = fixer.fix(
            CompileRequest(
                sourceCode = decompiledBroken,
                classFqn = "com.example.erasure.RawAndWildcardDemo",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )

        assertTrue(
            result.compiledSuccessfully,
            "Auto-fixer failed on raw/wildcard erasure:\n${result.finalCompileResult.rawOutput}\nFixed source:\n${result.fixedSource}"
        )
        assertEquals(0, result.remainingErrorCount)
    }

    @Test
    fun `fixes Fernflower synthetic bridge method name clash and invalid Override`() {
        val decompiledBroken = """
            package com.example.erasure;

            public class BridgeDemo implements Comparable<BridgeDemo> {
                private final int score;

                public BridgeDemo(int score) {
                    this.score = score;
                }

                @Override
                public int compareTo(BridgeDemo other) {
                    return Integer.compare(this.score, other.score);
                }

                // ${'$'}FF: synthetic method
                // ${'$'}FF: bridge method
                public int compareTo(Object var1) {
                    return this.compareTo((BridgeDemo) var1);
                }

                @Override
                public void helperNotInSuper() {
                }
            }
        """.trimIndent()

        val result = fixer.fix(
            CompileRequest(
                sourceCode = decompiledBroken,
                classFqn = "com.example.erasure.BridgeDemo",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )

        assertTrue(
            result.compiledSuccessfully,
            "Auto-fixer failed on bridge method / Override:\n${result.finalCompileResult.rawOutput}\nFixed source:\n${result.fixedSource}"
        )
        assertTrue(result.fixesApplied.any { it.contains("bridge", ignoreCase = true) })
        assertTrue(result.fixesApplied.any { it.contains("@Override") })
    }

    @Test
    fun `fixes unmarked bridge method erasure clash, stream collect erasure, and lambda return erasure`() {
        val decompiledBroken = """
            package com.example.erasure;

            import java.util.*;
            import java.util.function.Function;
            import java.util.stream.Collectors;

            public class StreamAndLambdaDemo implements Comparable<StreamAndLambdaDemo> {
                public int compareTo(StreamAndLambdaDemo o) {
                    return 0;
                }

                public int compareTo(Object var1) {
                    return this.compareTo((StreamAndLambdaDemo) var1);
                }

                public List<String> collectNames(List<Object> rawItems, Map rawMap) {
                    // Stream returning List<Object> assigned to List<String>
                    List<String> collected = rawItems.stream().collect(Collectors.toList());
                    // Lambda returning Object where String is expected
                    Function<String, String> lookup = k -> rawMap.get(k);
                    String first = lookup.apply("a");
                    collected.add(first);
                    return collected;
                }
            }
        """.trimIndent()

        val result = fixer.fix(
            CompileRequest(
                sourceCode = decompiledBroken,
                classFqn = "com.example.erasure.StreamAndLambdaDemo",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )

        assertTrue(
            result.compiledSuccessfully,
            "Auto-fixer failed on stream/lambda/unmarked bridge:\n${result.finalCompileResult.rawOutput}\nFixed source:\n${result.fixedSource}"
        )
    }

    @Test
    fun `fixes type argument out of bounds and nulltype cast combined with JVM array descriptor cast`() {
        val decompiledBroken = """
            package com.example.erasure;

            public class BoundsAndNullTypeDemo<T extends Number> {
                public BoundsAndNullTypeDemo<Object> makeRaw() {
                    Object n = (<nulltype>) null;
                    byte[][] arr = (byte[][])(([[B) n).clone();
                    return null;
                }
            }
        """.trimIndent()

        val result = fixer.fix(
            CompileRequest(
                sourceCode = decompiledBroken,
                classFqn = "com.example.erasure.BoundsAndNullTypeDemo",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )

        assertTrue(
            result.compiledSuccessfully,
            "Auto-fixer failed on type bounds / nulltype / array cast:\n${result.finalCompileResult.rawOutput}\nFixed source:\n${result.fixedSource}"
        )
    }

    @Test
    fun `fixes return stream collect inference, raw entrySet for-each, Class capture cast, and Optional erasure`() {
        val decompiledBroken = """
            package com.example.erasure;

            import java.util.*;
            import java.util.stream.Collectors;

            public class ComplexErasureDemo {
                public List<String> directReturnStream(List<Object> rawItems) {
                    return rawItems.stream().collect(Collectors.toList());
                }

                public int inspectEntriesAndClass(Map rawMap, Object anyObj, Optional rawOpt) {
                    int sum = 0;
                    for (Map.Entry<String, Integer> entry : rawMap.entrySet()) {
                        sum += entry.getKey().length() + entry.getValue();
                    }
                    Class<String> cls = (Class<String>) anyObj.getClass();
                    String val = rawOpt.orElse("");
                    return sum + cls.getSimpleName().length() + val.length();
                }
            }
        """.trimIndent()

        val result = fixer.fix(
            CompileRequest(
                sourceCode = decompiledBroken,
                classFqn = "com.example.erasure.ComplexErasureDemo",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )

        assertTrue(
            result.compiledSuccessfully,
            "Auto-fixer failed on complex erasure scenarios:\n${result.finalCompileResult.rawOutput}\nFixed source:\n${result.fixedSource}"
        )
    }

    @Test
    fun `fixes erasure errors cleanly under configured JDK 8 as well as current JDK`() {
        val envJdk = System.getenv("CLASS_WRITER_TEST_JDK8")
        val targetJdk = envJdk?.takeIf { it.isNotBlank() }?.let { java.nio.file.Paths.get(it) }
            ?.takeIf { java.nio.file.Files.isDirectory(it) }

        val broken = """
            package com.example.erasure;
            import java.util.*;
            public class Jdk8ErasureDemo {
                private void save(Long id, Map<String, String> attrs) {}
                public List<String> handle(List<Object> items, Map<Object, Object> attrs) {
                    save(1L, attrs);
                    List<String> copy = (List<String>) items;
                    for (String s : (List) items) {
                        copy.add(s);
                    }
                    return copy;
                }
            }
        """.trimIndent()

        val result = fixer.fix(
            CompileRequest(
                sourceCode = broken,
                classFqn = "com.example.erasure.Jdk8ErasureDemo",
                classpath = emptyList(),
                jdkHome = targetJdk,
                targetJavaVersion = 8
            )
        )
        assertTrue(
            result.compiledSuccessfully,
            "Auto-fixer failed on JDK 8/current JDK:\n${result.finalCompileResult.rawOutput}\nFixed:\n${result.fixedSource}"
        )
    }

    @Test
    fun `regression guard leaves unfixable syntax errors untouched without corrupting source`() {
        val syntaxBroken = """
            package com.example.erasure;
            public class SyntaxBroken {
                public void test() {
                    int x = ;
                }
            }
        """.trimIndent()

        val result = fixer.fix(
            CompileRequest(
                sourceCode = syntaxBroken,
                classFqn = "com.example.erasure.SyntaxBroken",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )

        assertFalse(result.compiledSuccessfully)
        assertEquals(syntaxBroken, result.fixedSource)
    }
}

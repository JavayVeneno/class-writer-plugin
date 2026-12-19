package com.classwriter.core.compile

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.archive.NestedJarRebuilder
import com.classwriter.core.bytecode.ClassMetadataInspector
import com.classwriter.core.model.ArchiveTarget
import com.classwriter.core.model.PatchSession
import com.classwriter.core.patch.ClassImportMatcher
import com.classwriter.core.patch.JavassistMethodPatcher
import com.classwriter.core.patch.MethodPatchMode
import com.classwriter.core.patch.MethodPatchRequest
import com.classwriter.core.verify.ArchiveVerifier
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.Opcodes
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.ZipEntry

class CompileAndPatchEngineTest {

    private val compiler = ExternalJavacCompiler()
    private val patcher = JavassistMethodPatcher()
    private val rebuilder = NestedJarRebuilder()
    private val verifier = ArchiveVerifier()

    @Test
    fun `compiles against Spring Boot nested BOOT-INF lib classpath, syncs inner classes, and runs patched bytecode`(@TempDir tempDir: Path) {
        // 1. Compile dependency class com.dep.Greeter -> Java 8
        val depCompile = compiler.compile(
            CompileRequest(
                sourceCode = """
                    package com.dep;
                    public class Greeter {
                        public static String prefix() { return "HELLO"; }
                    }
                """.trimIndent(),
                classFqn = "com.dep.Greeter",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )
        assertTrue(depCompile.success, "Dep compile failed: ${depCompile.rawOutput}")
        val depClassBytes = depCompile.compiledClasses.single().bytes
        assertEquals(Opcodes.V1_8, ClassMetadataInspector.inspect(depClassBytes).majorVersion)

        // 2. Compile initial com.biz.OrderService (with an inner class) -> Java 8
        val depDir = tempDir.resolve("dep-cp")
        val depClassFile = depDir.resolve("com/dep/Greeter.class")
        Files.createDirectories(depClassFile.parent)
        Files.write(depClassFile, depClassBytes)

        val bizV1Compile = compiler.compile(
            CompileRequest(
                sourceCode = """
                    package com.biz;
                    import com.dep.Greeter;
                    public class OrderService {
                        public String run() {
                            Runnable r = new Runnable() {
                                @Override public void run() {}
                            };
                            r.run();
                            return Greeter.prefix() + ":v1";
                        }
                    }
                """.trimIndent(),
                classFqn = "com.biz.OrderService",
                classpath = listOf(depDir),
                targetJavaVersion = 8
            )
        )
        assertTrue(bizV1Compile.success, "Biz v1 compile failed: ${bizV1Compile.rawOutput}")
        assertTrue(bizV1Compile.compiledClasses.any { it.relativeClassPath == "com/biz/OrderService\$1.class" })

        // 3. Assemble a Spring Boot Fat JAR with BOOT-INF/lib/dep.jar & BOOT-INF/lib/biz.jar (STORED)
        val depJarBytes = buildJarBytes(mapOf("com/dep/Greeter.class" to depClassBytes))
        val bizJarBytes = buildJarBytes(bizV1Compile.compiledClasses.associate { it.relativeClassPath to it.bytes })

        val fatJar = tempDir.resolve("spring-app.jar")
        ZipArchiveOutputStream(Files.newOutputStream(fatJar)).use { zos ->
            putEntry(zos, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMain-Class: org.springframework.boot.loader.JarLauncher\r\n\r\n".toByteArray(), ZipEntry.DEFLATED)
            putEntry(zos, "BOOT-INF/lib/dep.jar", depJarBytes, ZipEntry.STORED)
            putEntry(zos, "BOOT-INF/lib/biz.jar", bizJarBytes, ZipEntry.STORED)
        }

        // 4. Extract classpath automatically from fatJar for target inside BOOT-INF/lib/biz.jar
        val target = ArchiveTarget(fatJar, listOf("BOOT-INF/lib/biz.jar"), "com/biz/OrderService.class")
        val extractor = ClasspathExtractor(tempDir.resolve("cp-cache"))
        val extractedCp = extractor.extractClasspath(target)

        // Identify old owned inner classes before replacing
        val origBytes = ArchiveInspector.readEntryBytes(target)!!
        val ownedOldInners = ClassMetadataInspector.findOwnedInnerClassEntries(target, origBytes)
        assertTrue("com/biz/OrderService\$1.class" in ownedOldInners)

        // 5. Compile edited OrderService (removes old anonymous class, adds named Helper inner class)
        val bizV2Compile = compiler.compile(
            CompileRequest(
                sourceCode = """
                    package com.biz;
                    import com.dep.Greeter;
                    public class OrderService {
                        static class Helper {
                            static String tag() { return "patched-v2"; }
                        }
                        public String run() {
                            return Greeter.prefix() + ":" + Helper.tag();
                        }
                    }
                """.trimIndent(),
                classFqn = "com.biz.OrderService",
                classpath = extractedCp,
                targetJavaVersion = 8
            )
        )
        assertTrue(bizV2Compile.success, "Biz v2 compile failed: ${bizV2Compile.rawOutput}")
        assertEquals(Opcodes.V1_8, ClassMetadataInspector.inspect(bizV2Compile.compiledClasses.first().bytes).majorVersion)

        // 6. Stage patch session: delete stale owned inners, put all newly compiled classes
        val session = PatchSession(fatJar)
        val newEntryPaths = bizV2Compile.compiledClasses.map { it.relativeClassPath }.toSet()
        for (oldInner in ownedOldInners) {
            if (oldInner !in newEntryPaths) {
                session.delete(target.normalizedNestedChain, oldInner)
            }
        }
        for (compiled in bizV2Compile.compiledClasses) {
            session.put(target.normalizedNestedChain, compiled.relativeClassPath, compiled.bytes)
        }

        val patchedFatJar = tempDir.resolve("spring-app.patched.jar")
        rebuilder.rebuild(session, patchedFatJar)
        val report = verifier.verify(fatJar, patchedFatJar, session.listPatches(), expectedMaxMajorVersion = Opcodes.V1_8)
        assertTrue(report.passed, "Verification failed: ${report.issues}")

        // Old $1 inner class should be gone; new $Helper inner class should exist
        assertEquals(
            null,
            ArchiveInspector.readEntryBytes(ArchiveTarget(patchedFatJar, listOf("BOOT-INF/lib/biz.jar"), "com/biz/OrderService\$1.class"))
        )
        val newOrderBytes = ArchiveInspector.readEntryBytes(ArchiveTarget(patchedFatJar, listOf("BOOT-INF/lib/biz.jar"), "com/biz/OrderService.class"))!!
        val newHelperBytes = ArchiveInspector.readEntryBytes(ArchiveTarget(patchedFatJar, listOf("BOOT-INF/lib/biz.jar"), "com/biz/OrderService\$Helper.class"))!!

        // 7. Actually load and execute the patched bytecode in an isolated ClassLoader!
        val loader = InMemoryClassLoader(
            mapOf(
                "com.dep.Greeter" to depClassBytes,
                "com.biz.OrderService" to newOrderBytes,
                "com.biz.OrderService\$Helper" to newHelperBytes
            )
        )
        val clazz = loader.loadClass("com.biz.OrderService")
        val instance = clazz.getDeclaredConstructor().newInstance()
        val output = clazz.getMethod("run").invoke(instance) as String
        assertEquals("HELLO:patched-v2", output)
    }

    @Test
    fun `javassist single-method patch modifies only targeted overloaded obfuscated method and preserves version`() {
        val compiled = compiler.compile(
            CompileRequest(
                sourceCode = """
                    package com.obf;
                    public class A {
                        public String a(int x) { return "int:" + x; }
                        public String a(String s) { return "orig:" + s; }
                    }
                """.trimIndent(),
                classFqn = "com.obf.A",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )
        assertTrue(compiled.success, compiled.rawOutput)
        val origBytes = compiled.compiledClasses.single().bytes
        val meta = ClassMetadataInspector.inspect(origBytes)
        assertEquals(Opcodes.V1_8, meta.majorVersion)

        val targetMethod = meta.methods.first { it.name == "a" && it.descriptor == "(Ljava/lang/String;)Ljava/lang/String;" }
        val patchResult = patcher.patchMethod(
            MethodPatchRequest(
                originalClassBytes = origBytes,
                methodName = targetMethod.name,
                methodDescriptor = targetMethod.descriptor,
                mode = MethodPatchMode.REPLACE_BODY,
                codeSnippet = "{ return \"hotfix:\" + \$1; }"
            )
        )
        assertTrue(patchResult.success, "Javassist patch failed: ${patchResult.errorMessage}")
        val patchedBytes = patchResult.patchedBytes!!
        assertEquals(Opcodes.V1_8, ClassMetadataInspector.inspect(patchedBytes).majorVersion)

        val loader = InMemoryClassLoader(mapOf("com.obf.A" to patchedBytes))
        val cls = loader.loadClass("com.obf.A")
        val obj = cls.getDeclaredConstructor().newInstance()
        assertEquals("int:42", cls.getMethod("a", Int::class.javaPrimitiveType).invoke(obj, 42))
        assertEquals("hotfix:world", cls.getMethod("a", String::class.java).invoke(obj, "world"))
    }

    @Test
    fun `class import matcher auto-locates existing class in nested jar and infers destination for new inner class`(@TempDir tempDir: Path) {
        val v1 = compiler.compile(
            CompileRequest(
                sourceCode = "package com.vendor; public class FixMe { public int v() { return 1; } }",
                classFqn = "com.vendor.FixMe",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        ).compiledClasses.single().bytes

        val v2 = compiler.compile(
            CompileRequest(
                sourceCode = """
                    package com.vendor;
                    public class FixMe {
                        static class Extra { static int n() { return 2; } }
                        public int v() { return Extra.n(); }
                    }
                """.trimIndent(),
                classFqn = "com.vendor.FixMe",
                classpath = emptyList(),
                targetJavaVersion = 17
            )
        ).compiledClasses

        val fatJar = tempDir.resolve("vendor-app.jar")
        val innerJarBytes = buildJarBytes(mapOf("com/vendor/FixMe.class" to v1))
        ZipArchiveOutputStream(Files.newOutputStream(fatJar)).use { zos ->
            putEntry(zos, "BOOT-INF/lib/vendor-core.jar", innerJarBytes, ZipEntry.STORED)
        }

        val hotfixDir = tempDir.resolve("support-hotfix")
        Files.createDirectories(hotfixDir)
        val droppedFiles = v2.map { c ->
            val f = hotfixDir.resolve(c.relativeClassPath.substringAfterLast('/'))
            Files.write(f, c.bytes)
            f
        }

        val matches = ClassImportMatcher.matchClassFiles(fatJar, droppedFiles)
        assertEquals(2, matches.size)

        val mainMatch = matches.first { it.metadata.internalName == "com/vendor/FixMe" }
        assertFalse(mainMatch.isNewEntry)
        assertEquals(listOf("BOOT-INF/lib/vendor-core.jar"), mainMatch.selectedTarget?.normalizedNestedChain)
        assertEquals("com/vendor/FixMe.class", mainMatch.selectedTarget?.normalizedEntryPath)
        assertNotNull(mainMatch.versionWarning, "Should warn when importing Java 17 class into Java 8 archive")

        val extraMatch = matches.first { it.metadata.internalName == "com/vendor/FixMe\$Extra" }
        assertTrue(extraMatch.isNewEntry)
        assertEquals(listOf("BOOT-INF/lib/vendor-core.jar"), extraMatch.selectedTarget?.normalizedNestedChain)
        assertEquals("com/vendor/FixMe\$Extra.class", extraMatch.selectedTarget?.normalizedEntryPath)
    }

    @Test
    fun `metadata inspector detects encrypted class and infers baseline major version from sibling classes`(@TempDir tempDir: Path) {
        val encrypted = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())
        val encMeta = ClassMetadataInspector.inspect(encrypted)
        assertFalse(encMeta.isValidClassFile)
        assertTrue(encMeta.isEncryptedOrNonStandard)

        val plain = compiler.compile(
            CompileRequest(
                sourceCode = "package com.sec; public class Plain {}",
                classFqn = "com.sec.Plain",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        ).compiledClasses.single().bytes

        val jar = tempDir.resolve("enc-mix.jar")
        ZipArchiveOutputStream(Files.newOutputStream(jar)).use { zos ->
            putEntry(zos, "com/sec/Secret.class", encrypted, ZipEntry.DEFLATED)
            putEntry(zos, "com/sec/Plain.class", plain, ZipEntry.DEFLATED)
        }

        val baseline = ClassMetadataInspector.inferBaselineMajorVersion(jar)
        assertEquals(Opcodes.V1_8, baseline)
    }

    @Test
    fun `arg splitter handles quoted paths and -J agent options`() {
        val args = ExternalJavacCompiler.splitCommandArgs(
            "-J-javaagent:\"C:/Program Files/sec/agent.jar\" -Xlint:none"
        )
        assertEquals(listOf("-J-javaagent:C:/Program Files/sec/agent.jar", "-Xlint:none"), args)
    }

    @Test
    fun `sanitizer repairs Fernflower JVM array descriptor casts without touching strings or comments`() {
        val broken = """
            package com.example.jdbc;
            public class ArrayCastDemo {
                public byte[][] copy(Object tuple) {
                    String keepLiteral = "([[B) and ([Ljava/lang/String;)";
                    // comment ([[B) should stay untouched
                    /* block ([I) should stay untouched */
                    byte[][] tuple1 = (byte[][])(([[B)tuple).clone();
                    String[] names = (String[])(([Ljava/lang/String;)new Object[0]).clone();
                    return tuple1;
                }
            }
        """.trimIndent()

        val result = DecompiledSourceSanitizer.sanitize(broken)
        assertEquals(2, result.fixesApplied.size)
        assertTrue(result.sanitizedSource.contains("((byte[][])tuple).clone()"))
        assertTrue(result.sanitizedSource.contains("((java.lang.String[])new Object[0]).clone()"))
        assertTrue(result.sanitizedSource.contains("\"([[B) and ([Ljava/lang/String;)\""))
        assertTrue(result.sanitizedSource.contains("// comment ([[B)"))
        assertTrue(result.sanitizedSource.contains("/* block ([I)"))

        // Must now compile cleanly with javac!
        val compileResult = compiler.compile(
            CompileRequest(
                sourceCode = result.sanitizedSource,
                classFqn = "com.example.jdbc.ArrayCastDemo",
                classpath = emptyList(),
                targetJavaVersion = 8
            )
        )
        assertTrue(compileResult.success, "Sanitized source failed to compile: ${compileResult.rawOutput}")
    }

    @Test
    fun `javac error output has no mojibake under configured or default JDK`() {
        val envJdk = System.getenv("CLASS_WRITER_TEST_JDK8")
        val targetJdk = envJdk?.takeIf { it.isNotBlank() }?.let { java.nio.file.Paths.get(it) }
            ?.takeIf { Files.isDirectory(it) }
        val compileResult = compiler.compile(
            CompileRequest(
                sourceCode = "package com.err; public class Broken { int x = ; }",
                classFqn = "com.err.Broken",
                classpath = emptyList(),
                jdkHome = targetJdk,
                targetJavaVersion = 8
            )
        )
        assertFalse(compileResult.success)
        assertFalse(compileResult.rawOutput.contains('\uFFFD'), "Mojibake detected in javac output: ${compileResult.rawOutput}")
        assertTrue(compileResult.diagnostics.any { it.line == 1 }, "Expected line 1 diagnostic, got: ${compileResult.diagnostics}")
    }

    private class InMemoryClassLoader(private val classes: Map<String, ByteArray>) : ClassLoader(InMemoryClassLoader::class.java.classLoader) {
        override fun findClass(name: String): Class<*> {
            val bytes = classes[name] ?: throw ClassNotFoundException(name)
            return defineClass(name, bytes, 0, bytes.size)
        }
    }

    private fun buildJarBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipArchiveOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                putEntry(zos, name, bytes, ZipEntry.DEFLATED)
            }
        }
        return baos.toByteArray()
    }

    private fun putEntry(zos: ZipArchiveOutputStream, name: String, data: ByteArray, method: Int) {
        val entry = ZipArchiveEntry(name)
        entry.method = method
        if (method == ZipEntry.STORED) {
            entry.size = data.size.toLong()
            entry.compressedSize = data.size.toLong()
            val crc = CRC32()
            crc.update(data)
            entry.crc = crc.value
        } else {
            entry.size = data.size.toLong()
        }
        zos.putArchiveEntry(entry)
        zos.write(data)
        zos.closeArchiveEntry()
    }
}

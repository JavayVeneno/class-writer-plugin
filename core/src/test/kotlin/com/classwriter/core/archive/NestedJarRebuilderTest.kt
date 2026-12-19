package com.classwriter.core.archive

import com.classwriter.core.model.ArchiveTarget
import com.classwriter.core.model.PatchSession
import com.classwriter.core.model.RebuildOptions
import com.classwriter.core.model.SignaturePolicy
import com.classwriter.core.model.SignedArchiveException
import com.classwriter.core.verify.ArchiveVerifier
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Manifest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class NestedJarRebuilderTest {

    private val rebuilder = NestedJarRebuilder()
    private val verifier = ArchiveVerifier()

    @Test
    fun `spring boot fat jar keeps BOOT-INF lib jars STORED and preserves manifest order`(@TempDir tempDir: Path) {
        val originalClass = makeSimpleClass("com/example/BizService", "v1", Opcodes.V1_8)
        val patchedClass = makeSimpleClass("com/example/BizService", "v2", Opcodes.V1_8)
        val extraInnerClass = makeSimpleClass("com/example/BizService\$1", "inner", Opcodes.V1_8)
        val untouchedClass = makeSimpleClass("com/example/Untouched", "keep", Opcodes.V1_8)

        val bizJarBytes = buildJarBytes(
            entries = linkedMapOf(
                "META-INF/MANIFEST.MF" to simpleManifest("1.0"),
                "com/example/BizService.class" to originalClass,
                "com/example/BizService\$Old.class" to makeSimpleClass("com/example/BizService\$Old", "old", Opcodes.V1_8),
                "com/example/Untouched.class" to untouchedClass
            )
        )
        val otherLibBytes = buildJarBytes(
            entries = linkedMapOf(
                "META-INF/MANIFEST.MF" to simpleManifest("1.0"),
                "org/other/Lib.class" to makeSimpleClass("org/other/Lib", "lib", Opcodes.V1_8)
            )
        )

        val fatJar = tempDir.resolve("demo-app.jar")
        val fatManifest = (
            "Manifest-Version: 1.0\r\n" +
                "Main-Class: org.springframework.boot.loader.JarLauncher\r\n" +
                "Start-Class: com.example.DemoApplication\r\n" +
                "Spring-Boot-Version: 2.7.18\r\n" +
                "Spring-Boot-Classes: BOOT-INF/classes/\r\n" +
                "Spring-Boot-Lib: BOOT-INF/lib/\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        writeZip(fatJar) { zos ->
            putEntry(zos, "META-INF/MANIFEST.MF", fatManifest, ZipEntry.DEFLATED)
            putEntry(zos, "BOOT-INF/classes/com/example/DemoApplication.class", makeSimpleClass("com/example/DemoApplication", "app", Opcodes.V1_8), ZipEntry.DEFLATED)
            putEntry(zos, "BOOT-INF/lib/biz-service.jar", bizJarBytes, ZipEntry.STORED)
            putEntry(zos, "BOOT-INF/lib/other-lib.jar", otherLibBytes, ZipEntry.STORED)
        }

        // Verify ArchiveInspector auto-locates BizService inside BOOT-INF/lib/biz-service.jar
        val found = ArchiveInspector.findClassLocations(fatJar, "com/example/BizService")
        assertEquals(1, found.size)
        assertEquals(listOf("BOOT-INF/lib/biz-service.jar"), found[0].normalizedNestedChain)
        assertEquals("com/example/BizService.class", found[0].normalizedEntryPath)

        val session = PatchSession(fatJar)
        session.put(listOf("BOOT-INF/lib/biz-service.jar"), "com/example/BizService.class", patchedClass)
        session.put(listOf("BOOT-INF/lib/biz-service.jar"), "com/example/BizService\$1.class", extraInnerClass)
        session.delete(listOf("BOOT-INF/lib/biz-service.jar"), "com/example/BizService\$Old.class")

        val outputJar = tempDir.resolve("demo-app.patched.jar")
        val result = rebuilder.rebuild(session, outputJar)
        assertEquals(3, result.appliedPatches)

        val report = verifier.verify(fatJar, outputJar, session.listPatches(), expectedMaxMajorVersion = Opcodes.V1_8)
        assertTrue(report.passed, "Verification failed: ${report.issues}")
        assertEquals(2, report.checkedArchiveLayers)
        assertEquals(2, report.checkedClassEntries)

        // Confirm entry order and STORED method on both modified and untouched BOOT-INF/lib jars
        ZipFile(outputJar.toFile()).use { zf ->
            val names = zf.entriesInPhysicalOrder.toList().map { it.name }
            assertEquals("META-INF/MANIFEST.MF", names.first())

            val bizEntry = zf.getEntry("BOOT-INF/lib/biz-service.jar")
            assertNotNull(bizEntry)
            assertEquals(ZipEntry.STORED, bizEntry.method)
            assertEquals(bizEntry.size, bizEntry.compressedSize)

            val otherEntry = zf.getEntry("BOOT-INF/lib/other-lib.jar")
            assertNotNull(otherEntry)
            assertEquals(ZipEntry.STORED, otherEntry.method)
            assertArrayEquals(otherLibBytes, ArchiveInspector.readAllBytes(zf, otherEntry))
        }

        // Confirm inner jar contents
        assertArrayEquals(
            patchedClass,
            ArchiveInspector.readEntryBytes(
                ArchiveTarget(outputJar, listOf("BOOT-INF/lib/biz-service.jar"), "com/example/BizService.class")
            )
        )
        assertArrayEquals(
            extraInnerClass,
            ArchiveInspector.readEntryBytes(
                ArchiveTarget(outputJar, listOf("BOOT-INF/lib/biz-service.jar"), "com/example/BizService\$1.class")
            )
        )
        assertNull(
            ArchiveInspector.readEntryBytes(
                ArchiveTarget(outputJar, listOf("BOOT-INF/lib/biz-service.jar"), "com/example/BizService\$Old.class")
            )
        )
        assertArrayEquals(
            untouchedClass,
            ArchiveInspector.readEntryBytes(
                ArchiveTarget(outputJar, listOf("BOOT-INF/lib/biz-service.jar"), "com/example/Untouched.class")
            )
        )
    }

    @Test
    fun `three-level nested jar rebuilds cleanly bottom-up`(@TempDir tempDir: Path) {
        val v1 = makeSimpleClass("com/deep/Worker", "v1", Opcodes.V11)
        val v2 = makeSimpleClass("com/deep/Worker", "v2", Opcodes.V11)

        val level2Bytes = buildJarBytes(linkedMapOf("com/deep/Worker.class" to v1))
        val level1Bytes = buildJarBytes(
            entries = linkedMapOf("lib/deep.jar" to level2Bytes),
            storedEntries = setOf("lib/deep.jar")
        )
        val outerJar = tempDir.resolve("outer.ear")
        writeZip(outerJar) { zos ->
            putEntry(zos, "modules/mid.jar", level1Bytes, ZipEntry.STORED)
        }

        val locations = ArchiveInspector.findClassLocations(outerJar, "com/deep/Worker")
        assertEquals(1, locations.size)
        assertEquals(listOf("modules/mid.jar", "lib/deep.jar"), locations[0].normalizedNestedChain)

        val session = PatchSession(outerJar)
        session.put(locations[0], v2)

        val output = tempDir.resolve("outer.patched.ear")
        rebuilder.rebuild(session, output)

        val report = verifier.verify(outerJar, output, session.listPatches())
        assertTrue(report.passed, "Verification failed: ${report.issues}")
        assertEquals(3, report.checkedArchiveLayers)

        val readBack = ArchiveInspector.readEntryBytes(
            ArchiveTarget(output, listOf("modules/mid.jar", "lib/deep.jar"), "com/deep/Worker.class")
        )
        assertArrayEquals(v2, readBack)
    }

    @Test
    fun `executable jar preserves bash launch script preamble and remains readable by JDK ZipFile`(@TempDir tempDir: Path) {
        val preamble = "#!/bin/bash\n# Spring Boot executable script\nexec java -jar \"\$0\" \"\$@\"\nexit 0\n"
            .toByteArray(StandardCharsets.UTF_8)
        val v1 = makeSimpleClass("com/exec/Main", "old", Opcodes.V1_8)
        val v2 = makeSimpleClass("com/exec/Main", "new", Opcodes.V1_8)
        val jarBody = buildJarBytes(
            linkedMapOf(
                "META-INF/MANIFEST.MF" to simpleManifest("1.0", mainClass = "com.exec.Main"),
                "com/exec/Main.class" to v1
            )
        )

        val execJar = tempDir.resolve("runnable.jar")
        Files.newOutputStream(execJar).use { out ->
            out.write(preamble)
            out.write(jarBody)
        }

        assertEquals(preamble.size.toLong(), ArchiveUtils.detectPreambleLength(execJar))

        val session = PatchSession(execJar)
        session.put(emptyList(), "com/exec/Main.class", v2)

        val rebuilt = tempDir.resolve("runnable.patched.jar")
        rebuilder.rebuild(session, rebuilt)

        val report = verifier.verify(execJar, rebuilt, session.listPatches())
        assertTrue(report.passed, "Verification failed: ${report.issues}")

        // Verify exact preamble bytes at head of rebuilt file
        val actualHead = Files.readAllBytes(rebuilt).copyOfRange(0, preamble.size)
        assertArrayEquals(preamble, actualHead)

        // Verify JDK standard ZipFile reads it cleanly
        java.util.zip.ZipFile(rebuilt.toFile()).use { jdkZip ->
            val entry = jdkZip.getEntry("com/exec/Main.class")
            assertNotNull(entry)
            val bytes = jdkZip.getInputStream(entry).use { it.readBytes() }
            assertArrayEquals(v2, bytes)
        }
    }

    @Test
    fun `multi-release jar updates only targeted version entry`(@TempDir tempDir: Path) {
        val java8Class = makeSimpleClass("com/mr/Helper", "java8", Opcodes.V1_8)
        val java17Old = makeSimpleClass("com/mr/Helper", "java17-old", Opcodes.V17)
        val java17New = makeSimpleClass("com/mr/Helper", "java17-new", Opcodes.V17)

        val mrJar = tempDir.resolve("mr.jar")
        val mrManifest = "Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n".toByteArray(StandardCharsets.UTF_8)
        writeZip(mrJar) { zos ->
            putEntry(zos, "META-INF/MANIFEST.MF", mrManifest, ZipEntry.DEFLATED)
            putEntry(zos, "com/mr/Helper.class", java8Class, ZipEntry.DEFLATED)
            putEntry(zos, "META-INF/versions/17/com/mr/Helper.class", java17Old, ZipEntry.DEFLATED)
        }

        val matches = ArchiveInspector.findClassLocations(mrJar, "com/mr/Helper")
        assertEquals(2, matches.size)

        val session = PatchSession(mrJar)
        session.put(emptyList(), "META-INF/versions/17/com/mr/Helper.class", java17New)
        val out = tempDir.resolve("mr.patched.jar")
        rebuilder.rebuild(session, out)

        val report = verifier.verify(mrJar, out, session.listPatches())
        assertTrue(report.passed, "Verification failed: ${report.issues}")

        assertArrayEquals(java8Class, ArchiveInspector.readEntryBytes(ArchiveTarget(out, emptyList(), "com/mr/Helper.class")))
        assertArrayEquals(java17New, ArchiveInspector.readEntryBytes(ArchiveTarget(out, emptyList(), "META-INF/versions/17/com/mr/Helper.class")))
    }

    @Test
    fun `signed jar throws under PROMPT_OR_FAIL and strips cleanly under STRIP_SIGNATURES`(@TempDir tempDir: Path) {
        val v1 = makeSimpleClass("com/signed/Sec", "v1", Opcodes.V1_8)
        val v2 = makeSimpleClass("com/signed/Sec", "v2", Opcodes.V1_8)
        val signedManifest = (
            "Manifest-Version: 1.0\r\n" +
                "Main-Class: com.signed.Sec\r\n" +
                "\r\n" +
                "Name: com/signed/Sec.class\r\n" +
                "SHA-256-Digest: AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=\r\n" +
                "Sealed: true\r\n" +
                "\r\n" +
                "Name: com/signed/OnlyDigest.class\r\n" +
                "SHA-256-Digest: BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val signedJar = tempDir.resolve("signed.jar")
        writeZip(signedJar) { zos ->
            putEntry(zos, "META-INF/MANIFEST.MF", signedManifest, ZipEntry.DEFLATED)
            putEntry(zos, "META-INF/VENDOR.SF", "Signature-Version: 1.0\r\n".toByteArray(), ZipEntry.DEFLATED)
            putEntry(zos, "META-INF/VENDOR.RSA", byteArrayOf(0x30, 0x82.toByte(), 0x01, 0x02), ZipEntry.DEFLATED)
            putEntry(zos, "com/signed/Sec.class", v1, ZipEntry.DEFLATED)
        }

        val session = PatchSession(signedJar)
        session.put(emptyList(), "com/signed/Sec.class", v2)

        // PROMPT_OR_FAIL must block modification
        assertThrows(SignedArchiveException::class.java) {
            rebuilder.rebuild(
                session,
                tempDir.resolve("blocked.jar"),
                RebuildOptions(signaturePolicy = SignaturePolicy.PROMPT_OR_FAIL)
            )
        }

        // STRIP_SIGNATURES must remove .SF/.RSA and digest attributes while keeping Main-Class and Sealed
        val strippedOut = tempDir.resolve("stripped.jar")
        val rebuildResult = rebuilder.rebuild(
            session,
            strippedOut,
            RebuildOptions(signaturePolicy = SignaturePolicy.STRIP_SIGNATURES)
        )
        assertEquals(listOf("signed.jar"), rebuildResult.strippedSignatureLayers)

        val report = verifier.verify(signedJar, strippedOut, session.listPatches(), SignaturePolicy.STRIP_SIGNATURES)
        assertTrue(report.passed, "Verification failed: ${report.issues}")

        ZipFile(strippedOut.toFile()).use { zf ->
            assertNull(zf.getEntry("META-INF/VENDOR.SF"))
            assertNull(zf.getEntry("META-INF/VENDOR.RSA"))
            val mf = Manifest(zf.getInputStream(zf.getEntry("META-INF/MANIFEST.MF")))
            assertEquals("com.signed.Sec", mf.mainAttributes.getValue("Main-Class"))
            assertEquals("true", mf.getAttributes("com/signed/Sec.class")?.getValue("Sealed"))
            assertNull(mf.getAttributes("com/signed/Sec.class")?.getValue("SHA-256-Digest"))
            assertNull(mf.getAttributes("com/signed/OnlyDigest.class"))
        }
    }

    @Test
    fun `mixed encrypted jar preserves untouched encrypted class raw bytes and passes verifier`(@TempDir tempDir: Path) {
        val encryptedBytes = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 1, 2, 3, 4, 5, 6, 7, 8)
        val plainV1 = makeSimpleClass("com/mix/Plain", "v1", Opcodes.V1_8)
        val plainV2 = makeSimpleClass("com/mix/Plain", "v2", Opcodes.V1_8)

        val mixedJar = tempDir.resolve("mixed.jar")
        // Create using JDK ZipOutputStream (which sets data descriptors on DEFLATED entries!) to test raw copy compatibility
        ZipOutputStream(Files.newOutputStream(mixedJar)).use { zos ->
            zos.putNextEntry(ZipEntry("com/mix/EncryptedSecret.class"))
            zos.write(encryptedBytes)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("com/mix/Plain.class"))
            zos.write(plainV1)
            zos.closeEntry()
        }

        val origRawCompressed = ZipFile(mixedJar.toFile()).use { zf ->
            zf.getRawInputStream(zf.getEntry("com/mix/EncryptedSecret.class")).use { it.readBytes() }
        }

        val session = PatchSession(mixedJar)
        session.put(emptyList(), "com/mix/Plain.class", plainV2)

        val out = tempDir.resolve("mixed.patched.jar")
        rebuilder.rebuild(session, out)

        // Verifier must pass (must NOT falsely fail on untouched encrypted class!)
        val report = verifier.verify(mixedJar, out, session.listPatches())
        assertTrue(report.passed, "Verifier should pass on mixed encrypted jar: ${report.issues}")

        // Verify untouched encrypted class kept exact raw compressed bytes AND logical bytes
        ZipFile(out.toFile()).use { zf ->
            val encEntry = zf.getEntry("com/mix/EncryptedSecret.class")
            assertNotNull(encEntry)
            val newRawCompressed = zf.getRawInputStream(encEntry).use { it.readBytes() }
            assertArrayEquals(origRawCompressed, newRawCompressed)
            assertArrayEquals(encryptedBytes, ArchiveInspector.readAllBytes(zf, encEntry))
        }
    }

    @Test
    fun `verifier rejects corrupted patched class and warns on higher bytecode version`(@TempDir tempDir: Path) {
        val jar = tempDir.resolve("test.jar")
        writeZip(jar) { zos ->
            putEntry(zos, "com/a/Demo.class", makeSimpleClass("com/a/Demo", "v1", Opcodes.V1_8), ZipEntry.DEFLATED)
        }

        // Case 1: invalid class magic -> ERROR
        val badSession = PatchSession(jar)
        badSession.put(emptyList(), "com/a/Demo.class", byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07))
        val badOut = tempDir.resolve("bad.jar")
        rebuilder.rebuild(badSession, badOut)
        val badReport = verifier.verify(jar, badOut, badSession.listPatches())
        assertFalse(badReport.passed)
        assertTrue(badReport.errors.any { it.message.contains("Invalid JVM class magic") })

        // Case 2: Java 17 class targeting Java 8 baseline -> WARNING (still passes)
        val hiSession = PatchSession(jar)
        hiSession.put(emptyList(), "com/a/Demo.class", makeSimpleClass("com/a/Demo", "v17", Opcodes.V17))
        val hiOut = tempDir.resolve("hi.jar")
        rebuilder.rebuild(hiSession, hiOut)
        val hiReport = verifier.verify(jar, hiOut, hiSession.listPatches(), expectedMaxMajorVersion = Opcodes.V1_8)
        assertTrue(hiReport.passed)
        assertTrue(hiReport.warnings.any { it.message.contains("higher than target baseline") })
    }

    @Test
    fun `spring boot fat jar text resources in BOOT-INF classes and nested jars update losslessly`(@TempDir tempDir: Path) {
        val innerBytes = buildJarBytes(
            linkedMapOf("META-INF/spring.factories" to "org.example.A=com.old.Impl\n".toByteArray(StandardCharsets.UTF_8))
        )
        val fatJar = tempDir.resolve("config-app.jar")
        writeZip(fatJar) { zos ->
            putEntry(zos, "META-INF/MANIFEST.MF", simpleManifest("1.0", mainClass = "org.springframework.boot.loader.JarLauncher"), ZipEntry.DEFLATED)
            putEntry(zos, "BOOT-INF/classes/application.yml", "server:\n  port: 8080\n".toByteArray(StandardCharsets.UTF_8), ZipEntry.DEFLATED)
            putEntry(zos, "BOOT-INF/lib/biz.jar", innerBytes, ZipEntry.STORED)
        }

        val session = PatchSession(fatJar)
        val newYml = "server:\n  port: 9090\n".toByteArray(StandardCharsets.UTF_8)
        val newFactories = "org.example.A=com.new.Impl\n".toByteArray(StandardCharsets.UTF_8)
        session.put(emptyList(), "BOOT-INF/classes/application.yml", newYml)
        session.put(listOf("BOOT-INF/lib/biz.jar"), "META-INF/spring.factories", newFactories)

        val outJar = tempDir.resolve("config-app.patched.jar")
        rebuilder.rebuild(session, outJar)
        val report = verifier.verify(fatJar, outJar, session.listPatches())
        assertTrue(report.passed, "Verification failed: ${report.issues}")

        assertArrayEquals(newYml, ArchiveInspector.readEntryBytes(ArchiveTarget(outJar, emptyList(), "BOOT-INF/classes/application.yml")))
        assertArrayEquals(newFactories, ArchiveInspector.readEntryBytes(ArchiveTarget(outJar, listOf("BOOT-INF/lib/biz.jar"), "META-INF/spring.factories")))
    }

    companion object {
        fun makeSimpleClass(internalName: String, returnLiteral: String, version: Int = Opcodes.V1_8): ByteArray {
            val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
            cw.visit(version, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
            val init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
            init.visitCode()
            init.visitVarInsn(Opcodes.ALOAD, 0)
            init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            init.visitInsn(Opcodes.RETURN)
            init.visitMaxs(1, 1)
            init.visitEnd()

            val m = cw.visitMethod(Opcodes.ACC_PUBLIC, "tag", "()Ljava/lang/String;", null, null)
            m.visitCode()
            m.visitLdcInsn(returnLiteral)
            m.visitInsn(Opcodes.ARETURN)
            m.visitMaxs(1, 1)
            m.visitEnd()

            cw.visitEnd()
            return cw.toByteArray()
        }

        private fun simpleManifest(version: String, mainClass: String? = null): ByteArray {
            val sb = StringBuilder("Manifest-Version: $version\r\n")
            if (mainClass != null) sb.append("Main-Class: $mainClass\r\n")
            sb.append("\r\n")
            return sb.toString().toByteArray(StandardCharsets.UTF_8)
        }

        private fun buildJarBytes(
            entries: Map<String, ByteArray>,
            storedEntries: Set<String> = emptySet()
        ): ByteArray {
            val baos = ByteArrayOutputStream()
            ZipArchiveOutputStream(baos).use { zos ->
                for ((name, data) in entries) {
                    val method = if (name in storedEntries) ZipEntry.STORED else ZipEntry.DEFLATED
                    putEntry(zos, name, data, method)
                }
            }
            return baos.toByteArray()
        }

        private fun writeZip(path: Path, block: (ZipArchiveOutputStream) -> Unit) {
            ZipArchiveOutputStream(Files.newOutputStream(path)).use(block)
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
}

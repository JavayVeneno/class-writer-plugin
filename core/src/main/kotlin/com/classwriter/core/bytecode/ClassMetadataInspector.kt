package com.classwriter.core.bytecode

import com.classwriter.core.archive.ArchiveInspector
import com.classwriter.core.model.ArchiveTarget
import com.classwriter.core.verify.ArchiveVerifier
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import java.nio.file.Path

data class MethodSignatureInfo(
    val name: String,
    val descriptor: String,
    val access: Int,
    val returnType: String,
    val parameterTypes: List<String>,
    val parameterNames: List<String>,
    val isSynthetic: Boolean,
    val isBridge: Boolean,
    val isStatic: Boolean,
    val isAbstract: Boolean,
    val isNative: Boolean
) {
    fun displaySignature(): String {
        val params = parameterTypes.mapIndexed { idx, t ->
            val pName = parameterNames.getOrNull(idx) ?: "arg$idx"
            "$t $pName"
        }.joinToString(", ")
        val prefix = if (isStatic) "static " else ""
        return if (name == "<init>") {
            "<init>($params)"
        } else {
            "$prefix$returnType $name($params)"
        }
    }
}

data class ClassMetadata(
    val isValidClassFile: Boolean,
    val isEncryptedOrNonStandard: Boolean,
    val magicHex: String,
    val majorVersion: Int = 0,
    val minorVersion: Int = 0,
    val javaVersionLabel: String = "Unknown",
    val javaReleaseNumber: Int? = null,
    val internalName: String? = null,
    val fqn: String? = null,
    val packageName: String? = null,
    val simpleName: String? = null,
    val superName: String? = null,
    val interfaces: List<String> = emptyList(),
    val ownedInnerClassInternalNames: Set<String> = emptySet(),
    val outerClassInternalName: String? = null,
    val nestHostInternalName: String? = null,
    val methods: List<MethodSignatureInfo> = emptyList(),
    val hasMethodParametersAttr: Boolean = false,
    val parseError: String? = null
)

object ClassMetadataInspector {

    fun inspect(bytes: ByteArray): ClassMetadata {
        if (bytes.size < 8) {
            return ClassMetadata(
                isValidClassFile = false,
                isEncryptedOrNonStandard = true,
                magicHex = bytes.take(4).joinToString("") { "%02X".format(it) },
                parseError = "File smaller than 8 bytes"
            )
        }
        val magic = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val magicHex = "0x%08X".format(magic)
        if (magic != 0xCAFEBABE.toInt()) {
            return ClassMetadata(
                isValidClassFile = false,
                isEncryptedOrNonStandard = true,
                magicHex = magicHex,
                parseError = "Non-standard class header ($magicHex); bytecode may be encrypted"
            )
        }

        val minor = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
        val major = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
        val releaseNum = if (major >= 49) major - 44 else null
        val versionLabel = ArchiveVerifier.majorVersionToJava(major)

        return try {
            val reader = ClassReader(bytes)
            val node = ClassNode(Opcodes.ASM9)
            reader.accept(node, ClassReader.SKIP_FRAMES)

            val internalName = node.name
            val fqn = internalName.replace('/', '.')
            val lastSlash = internalName.lastIndexOf('/')
            val packageName = if (lastSlash > 0) internalName.substring(0, lastSlash).replace('/', '.') else ""
            val simpleName = if (lastSlash >= 0) internalName.substring(lastSlash + 1) else internalName

            val ownedInners = LinkedHashSet<String>()
            val prefix = "$internalName$"
            if (node.innerClasses != null) {
                for (ic in node.innerClasses) {
                    if (ic.name != internalName && (ic.outerName == internalName || ic.name.startsWith(prefix))) {
                        ownedInners.add(ic.name)
                    }
                }
            }
            if (node.nestMembers != null) {
                for (member in node.nestMembers) {
                    if (member != internalName && member.startsWith(prefix)) {
                        ownedInners.add(member)
                    }
                }
            }

            var hasParamsAttr = false
            val methods = mutableListOf<MethodSignatureInfo>()
            for (m in node.methods) {
                val methodType = Type.getMethodType(m.desc)
                val paramTypes = methodType.argumentTypes.map { formatType(it) }
                val retType = formatType(methodType.returnType)
                val paramNames = mutableListOf<String>()
                if (!m.parameters.isNullOrEmpty()) {
                    hasParamsAttr = true
                    for (p in m.parameters) {
                        paramNames.add(p.name ?: "")
                    }
                }
                methods.add(
                    MethodSignatureInfo(
                        name = m.name,
                        descriptor = m.desc,
                        access = m.access,
                        returnType = retType,
                        parameterTypes = paramTypes,
                        parameterNames = paramNames,
                        isSynthetic = (m.access and Opcodes.ACC_SYNTHETIC) != 0,
                        isBridge = (m.access and Opcodes.ACC_BRIDGE) != 0,
                        isStatic = (m.access and Opcodes.ACC_STATIC) != 0,
                        isAbstract = (m.access and Opcodes.ACC_ABSTRACT) != 0,
                        isNative = (m.access and Opcodes.ACC_NATIVE) != 0
                    )
                )
            }

            ClassMetadata(
                isValidClassFile = true,
                isEncryptedOrNonStandard = false,
                magicHex = magicHex,
                majorVersion = major,
                minorVersion = minor,
                javaVersionLabel = versionLabel,
                javaReleaseNumber = releaseNum,
                internalName = internalName,
                fqn = fqn,
                packageName = packageName,
                simpleName = simpleName,
                superName = node.superName,
                interfaces = node.interfaces?.toList() ?: emptyList(),
                ownedInnerClassInternalNames = ownedInners,
                outerClassInternalName = node.outerClass,
                nestHostInternalName = node.nestHostClass,
                methods = methods,
                hasMethodParametersAttr = hasParamsAttr
            )
        } catch (ex: Exception) {
            ClassMetadata(
                isValidClassFile = false,
                isEncryptedOrNonStandard = true,
                magicHex = magicHex,
                majorVersion = major,
                minorVersion = minor,
                javaVersionLabel = versionLabel,
                javaReleaseNumber = releaseNum,
                parseError = "ASM failed to parse class file: ${ex.message}"
            )
        }
    }

    /**
     * Extracts the entry-path prefix before the class internal name, e.g.:
     * - "BOOT-INF/classes/com/foo/Bar.class" with internalName "com/foo/Bar" -> "BOOT-INF/classes/"
     * - "META-INF/versions/17/com/foo/Bar.class" -> "META-INF/versions/17/"
     * - "com/foo/Bar.class" -> ""
     */
    fun extractEntryPrefix(entryPath: String, internalName: String): String {
        val normalized = ArchiveTarget.normalizeZipPath(entryPath)
        val suffix = "${ArchiveTarget.normalizeZipPath(internalName)}.class"
        return if (normalized.endsWith(suffix)) {
            normalized.removeSuffix(suffix)
        } else {
            when {
                normalized.startsWith("BOOT-INF/classes/") -> "BOOT-INF/classes/"
                normalized.startsWith("WEB-INF/classes/") -> "WEB-INF/classes/"
                normalized.startsWith("META-INF/versions/") -> {
                    val rest = normalized.removePrefix("META-INF/versions/")
                    val slash = rest.indexOf('/')
                    if (slash > 0) "META-INF/versions/${rest.substring(0, slash + 1)}" else ""
                }
                else -> ""
            }
        }
    }

    /**
     * Accurately identifies existing inner/anonymous/local class entry paths in the same archive layer
     * belonging to the compilation unit of [primaryTarget], using InnerClasses / NestMembers / NestHost / OuterClass
     * attributes so unrelated classes are never accidentally deleted.
     */
    fun findOwnedInnerClassEntries(
        primaryTarget: ArchiveTarget,
        primaryBytes: ByteArray
    ): Set<String> {
        if (primaryTarget.isStandaloneClass) return emptySet()
        val meta = inspect(primaryBytes)
        val internalName = meta.internalName ?: return emptySet()
        val entryPrefix = extractEntryPrefix(primaryTarget.normalizedEntryPath, internalName)
        val candidatePrefix = "$entryPrefix$internalName$"

        val candidates = ArchiveInspector.listSiblingEntryNames(
            outerFile = primaryTarget.outerFile,
            nestedChain = primaryTarget.normalizedNestedChain
        ) { name -> name.startsWith(candidatePrefix) && name.endsWith(".class") }

        if (candidates.isEmpty()) return emptySet()

        val owned = LinkedHashSet<String>()
        // Direct InnerClasses / NestMembers declared by primary class
        for (innerInternal in meta.ownedInnerClassInternalNames) {
            val expectedPath = "$entryPrefix$innerInternal.class"
            if (expectedPath in candidates) {
                owned.add(expectedPath)
            }
        }

        // Also inspect candidate classes (e.g. deeply nested Foo$Bar$1) to verify ownership via OuterClass / NestHost / InnerClasses
        for (candidatePath in candidates) {
            if (candidatePath in owned) continue
            val candidateBytes = ArchiveInspector.readEntryBytes(
                ArchiveTarget(primaryTarget.outerFile, primaryTarget.normalizedNestedChain, candidatePath)
            ) ?: continue
            val candMeta = inspect(candidateBytes)
            if (!candMeta.isValidClassFile) continue
            val candInternal = candMeta.internalName ?: continue
            val belongsToPrimary = candMeta.nestHostInternalName == internalName ||
                candMeta.outerClassInternalName == internalName ||
                (candMeta.outerClassInternalName?.startsWith("$internalName$") == true) ||
                candInternal.startsWith("$internalName$")
            if (belongsToPrimary) {
                owned.add(candidatePath)
            }
        }
        return owned
    }

    /**
     * Scans up to [sampleLimit] standard .class files inside the same archive layer to determine
     * the baseline JVM bytecode major version (helpful when the target class itself is encrypted).
     */
    fun inferBaselineMajorVersion(
        outerFile: Path,
        nestedChain: List<String> = emptyList(),
        sampleLimit: Int = 25
    ): Int? {
        if (outerFile.fileName.toString().endsWith(".class", ignoreCase = true)) {
            val bytes = java.nio.file.Files.readAllBytes(outerFile)
            val meta = inspect(bytes)
            return if (meta.isValidClassFile) meta.majorVersion else null
        }
        return ArchiveInspector.withArchiveLayer(outerFile, nestedChain) { zip ->
            val counts = HashMap<Int, Int>()
            var sampled = 0
            val entries = zip.entriesInPhysicalOrder
            while (entries.hasMoreElements() && sampled < sampleLimit) {
                val e = entries.nextElement()
                if (e.isDirectory || !e.name.endsWith(".class", ignoreCase = true)) continue
                if (e.name.startsWith("META-INF/versions/")) continue
                if (e.name.endsWith("module-info.class")) continue
                val bytes = ArchiveInspector.readAllBytes(zip, e)
                val meta = inspect(bytes)
                if (meta.isValidClassFile && meta.majorVersion >= 49) {
                    counts[meta.majorVersion] = (counts[meta.majorVersion] ?: 0) + 1
                    sampled++
                }
            }
            counts.maxByOrNull { it.value }?.key
        }
    }

    private fun formatType(type: Type): String = when (type.sort) {
        Type.VOID -> "void"
        Type.BOOLEAN -> "boolean"
        Type.CHAR -> "char"
        Type.BYTE -> "byte"
        Type.SHORT -> "short"
        Type.INT -> "int"
        Type.FLOAT -> "float"
        Type.LONG -> "long"
        Type.DOUBLE -> "double"
        Type.ARRAY -> formatType(type.elementType) + "[]".repeat(type.dimensions)
        Type.OBJECT -> type.className
        else -> type.className
    }
}

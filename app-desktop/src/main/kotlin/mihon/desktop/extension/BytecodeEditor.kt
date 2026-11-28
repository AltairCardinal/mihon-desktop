package mihon.desktop.extension

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry

internal fun resolveDex2JarMethodName(
    emittedName: String,
    descriptor: String,
    hostCandidates: List<Pair<String, String>>,
): String {
    if (emittedName.startsWith('<')) return emittedName
    val matchingDescriptor = hostCandidates.filter { (_, actualDescriptor) -> actualDescriptor == descriptor }
    if (matchingDescriptor.any { (actualName) -> actualName == emittedName }) return emittedName
    return matchingDescriptor.asSequence()
        .map { (actualName) -> actualName }
        .filter { actualName -> actualName.replace('-', '_') == emittedName }
        .distinct()
        .singleOrNull()
        ?: emittedName
}

/**
 * Post-processes a JAR produced by dex2jar to fix common bytecode issues.
 *
 * dex2jar sometimes emits incorrect stack map frames (the JVM verifier rejects
 * them with VerifyError on JVM 8+). This editor re-reads each class through ASM
 * with COMPUTE_FRAMES so all frame tables are recomputed from scratch.
 *
 * The ClassWriter resolves the converted archive's classes before consulting
 * the host classpath, then falls back to java/lang/Object for unknown types.
 */
object BytecodeEditor {

    /**
     * Reads [inputJar], re-processes every `.class` entry through ASM with
     * COMPUTE_FRAMES, and writes the result to [outputJar].
     *
     * Non-class entries (resources, manifests, etc.) are copied unchanged.
     * If reprocessing a specific class fails, the original bytes are kept.
     */
    fun fixBytecode(inputJar: File, outputJar: File) =
        fixBytecode(inputJar, outputJar, repairPinnedKomiicComparator = false)

    internal fun fixBytecode(inputJar: File, outputJar: File, repairPinnedKomiicComparator: Boolean) {
        JarFile(inputJar).use { jar ->
            val entries = jar.entries().asSequence().toList()
            val entryBytes = entries.associate { entry -> entry.name to jar.getInputStream(entry).readBytes() }
            val inputClasses = entryBytes
                .filterKeys { it.endsWith(".class") }
                .mapKeys { (name) -> name.removeSuffix(".class") }
            val methodNameResolver = HostMethodNameResolver(inputClasses.keys)
            val archiveParents = inputClasses.mapNotNull { (name, bytes) ->
                runCatching { ClassReader(bytes).superName }.getOrNull()?.let { name to it }
            }.toMap()
            val erasedAllocationRepair = Dex2JarErasedAllocationRepair(inputClasses)
            JarOutputStream(outputJar.outputStream()).use { out ->
                entries.forEach { entry ->
                    val inputBytes = entryBytes.getValue(entry.name)
                    val outputBytes = if (entry.name.endsWith(".class")) {
                        fixClass(
                            inputBytes,
                            methodNameResolver,
                            erasedAllocationRepair,
                            archiveParents,
                            repairPinnedKomiicComparator,
                        )
                    } else {
                        inputBytes
                    }
                    val newEntry = ZipEntry(entry.name)
                    out.putNextEntry(newEntry)
                    out.write(outputBytes)
                    out.closeEntry()
                }
            }
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Internal
    // ──────────────────────────────────────────────────────────────

    private fun fixClass(
        bytes: ByteArray,
        methodNameResolver: HostMethodNameResolver,
        erasedAllocationRepair: Dex2JarErasedAllocationRepair,
        archiveParents: Map<String, String>,
        repairPinnedKomiicComparator: Boolean,
    ): ByteArray {
        return try {
            val reader = ClassReader(bytes)
            val classNode = ClassNode(Opcodes.ASM9)
            reader.accept(classNode, ClassReader.SKIP_FRAMES)
            if (repairPinnedKomiicComparator) restoreKomiicChapterComparator(classNode)
            erasedAllocationRepair.repair(classNode)
            val writer = LenientClassWriter(reader, ClassWriter.COMPUTE_FRAMES, archiveParents)
            val visitor = MethodCallRepairingClassVisitor(writer, methodNameResolver)
            // Existing frames were skipped while reading; let COMPUTE_FRAMES redo them.
            classNode.accept(visitor)
            writer.toByteArray()
        } catch (_: Exception) {
            // If ASM fails (e.g. malformed class), keep the original bytes so the
            // extension JAR is still usable for non-broken classes.
            bytes
        }
    }

    /**
     * The pinned APK's DEX allocates y0 as the capture of h(Object, byte=1).
     * dex2jar uses the erased Object constructor owner for that allocation.
     */
    private fun restoreKomiicChapterComparator(node: ClassNode) {
        if (node.name == "y0" && node.superName == "java/lang/Object" &&
            node.interfaces.contains("java/util/Comparator") && node.methods.none { it.name == "<init>" }
        ) {
            node.methods.add(
                MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                    instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
                    instructions.add(MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false))
                    instructions.add(InsnNode(Opcodes.RETURN))
                },
            )
        }
        if (node.name != "keiyoushi/source/Generated") return
        for (method in node.methods) {
            val instructions = method.instructions.toArray().filter { it.opcode >= 0 }
            for (capture in instructions.windowed(7)) {
                val wrapper = capture[0] as? TypeInsnNode ?: continue
                val erased = capture[2] as? TypeInsnNode ?: continue
                val erasedConstructor = capture[4] as? MethodInsnNode ?: continue
                val wrapperConstructor = capture[6] as? MethodInsnNode ?: continue
                if (wrapper.opcode != Opcodes.NEW || wrapper.desc != "h" || capture[1].opcode != Opcodes.DUP ||
                    erased.opcode != Opcodes.NEW || erased.desc != "java/lang/Object" ||
                    capture[3].opcode != Opcodes.DUP ||
                    erasedConstructor.opcode != Opcodes.INVOKESPECIAL ||
                    erasedConstructor.owner != "java/lang/Object" ||
                    erasedConstructor.name != "<init>" || erasedConstructor.desc != "()V" ||
                    capture[5].opcode != Opcodes.ICONST_1 || wrapperConstructor.opcode != Opcodes.INVOKESPECIAL ||
                    wrapperConstructor.owner != "h" || wrapperConstructor.name != "<init>" ||
                    wrapperConstructor.desc != "(Ljava/lang/Object;B)V"
                ) {
                    continue
                }
                erased.desc = "y0"
                erasedConstructor.owner = "y0"
            }
        }
    }

    private class MethodCallRepairingClassVisitor(
        writer: ClassWriter,
        private val methodNameResolver: HostMethodNameResolver,
    ) : ClassVisitor(Opcodes.ASM9, writer) {
        override fun visitMethod(
            access: Int,
            name: String?,
            descriptor: String?,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor {
            val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
            return object : MethodVisitor(Opcodes.ASM9, delegate) {
                override fun visitMethodInsn(
                    opcode: Int,
                    owner: String,
                    name: String,
                    descriptor: String,
                    isInterface: Boolean,
                ) {
                    val resolvedName = methodNameResolver.resolve(owner, name, descriptor)
                    val resolvedDescriptor = resolvePageConstructorDescriptor(owner, name, descriptor)
                    super.visitMethodInsn(opcode, owner, resolvedName, resolvedDescriptor, isInterface)
                }
            }
        }
    }

    private fun resolvePageConstructorDescriptor(owner: String, name: String, descriptor: String): String {
        if (owner != PAGE_OWNER || name != "<init>") return descriptor
        return when (descriptor) {
            PAGE_URI_DESCRIPTOR -> PAGE_OBJECT_DESCRIPTOR
            PAGE_URI_DEFAULT_DESCRIPTOR -> PAGE_OBJECT_DEFAULT_DESCRIPTOR
            else -> descriptor
        }
    }

    private class HostMethodNameResolver(private val inputClassNames: Set<String>) {
        private val cache = mutableMapOf<MethodCall, String?>()

        fun resolve(owner: String, emittedName: String, descriptor: String): String {
            if (owner in inputClassNames || emittedName.startsWith('<')) return emittedName
            val call = MethodCall(owner, emittedName, descriptor)
            if (!cache.containsKey(call)) cache[call] = findHostMethodName(call)
            return cache[call] ?: emittedName
        }

        private fun findHostMethodName(call: MethodCall): String? {
            val ownerClass = try {
                Class.forName(call.owner.replace('/', '.'), false, BytecodeEditor::class.java.classLoader)
            } catch (_: ClassNotFoundException) {
                return null
            } catch (_: LinkageError) {
                return null
            } catch (_: SecurityException) {
                return null
            }
            return try {
                val candidates = ownerClass.declaredMethods.map { method ->
                    method.name to Type.getMethodDescriptor(method)
                }
                resolveDex2JarMethodName(call.emittedName, call.descriptor, candidates)
                    .takeIf { it != call.emittedName }
            } catch (_: LinkageError) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
    }

    private data class MethodCall(
        val owner: String,
        val emittedName: String,
        val descriptor: String,
    )

    private const val PAGE_OWNER = "eu/kanade/tachiyomi/source/model/Page"
    private const val PAGE_URI_DESCRIPTOR = "(ILjava/lang/String;Ljava/lang/String;Landroid/net/Uri;)V"
    private const val PAGE_OBJECT_DESCRIPTOR = "(ILjava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V"
    private const val PAGE_URI_DEFAULT_DESCRIPTOR =
        "(ILjava/lang/String;Ljava/lang/String;Landroid/net/Uri;ILkotlin/jvm/internal/DefaultConstructorMarker;)V"
    private const val PAGE_OBJECT_DEFAULT_DESCRIPTOR =
        "(ILjava/lang/String;Ljava/lang/String;Ljava/lang/Object;ILkotlin/jvm/internal/DefaultConstructorMarker;)V"

    /**
     * ClassWriter that falls back to java/lang/Object when a type hierarchy
     * lookup fails. Required because extension classes extend android.* types
     * that are only available as stubs and may not satisfy the ClassWriter's
     * class-loading requirements.
     */
    private class LenientClassWriter(
        reader: ClassReader,
        flags: Int,
        private val archiveParents: Map<String, String>,
    ) : ClassWriter(reader, flags) {

        private fun archiveHierarchy(type: String): Set<String> = buildSet {
            var current: String? = type
            while (current != null && add(current)) {
                current = archiveParents[current]
            }
        }

        override fun getCommonSuperClass(type1: String, type2: String): String {
            if (type1 in archiveParents || type2 in archiveParents) {
                val secondHierarchy = archiveHierarchy(type2)
                archiveHierarchy(type1).firstOrNull { it in secondHierarchy }?.let { return it }
            }
            return try {
                super.getCommonSuperClass(type1, type2)
            } catch (_: Exception) {
                "java/lang/Object"
            }
        }
    }
}

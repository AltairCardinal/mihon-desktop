package mihon.desktop.extension

import com.googlecode.d2j.Field
import com.googlecode.d2j.Method
import com.googlecode.d2j.dex.Dex2jar
import com.googlecode.d2j.reader.DexFileReader
import com.googlecode.d2j.reader.Op
import com.googlecode.d2j.visitors.DexClassVisitor
import com.googlecode.d2j.visitors.DexCodeVisitor
import com.googlecode.d2j.visitors.DexFileVisitor
import com.googlecode.d2j.visitors.DexMethodVisitor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import java.io.File
import java.net.URLClassLoader
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/** Exports original APK code for an Android-only parent classloader; no Desktop ABI rewrites. */
@Tag("android-source-preparation")
class Sb07AndroidArtifactPreparationTest {
    @Test
    fun `original APK allocates its account callback with the concrete reference type`() {
        recordDexProof()
    }

    @Test
    fun `original APK allocates its client singleton with the concrete type`() {
        recordDexProof(singleton = true)
    }

    private fun recordDexProof(singleton: Boolean = false, preferencesInitializer: Boolean = false) {
        Sb07RealExtensionFixture.isolatePreferences()
        val apk = Sb07RealExtensionFixture.artifact("hanabimanga", "apk")
        assertEquals(HANABI_APK_SHA, sha256(apk))
        val allocations = mutableListOf<String>()
        val constructors = mutableListOf<String>()
        val staticStores = mutableListOf<String>()
        val targetClass = if (singleton) "Lv;" else "Lkeiyoushi/source/Generated;"
        val targetMethod = when {
            singleton -> "<clinit>"
            preferencesInitializer -> "<init>"
            else -> "setupPreferenceScreen"
        }
        JarFile(apk).use { archive ->
            archive.entries().asSequence().filter { it.name.matches(Regex("classes[0-9]*\\.dex")) }.forEach { dex ->
                val reader = DexFileReader(archive.getInputStream(dex).use { it.readBytes() })
                reader.accept(
                    object : DexFileVisitor() {
                        override fun visit(
                            access: Int,
                            name: String,
                            superName: String?,
                            interfaces: Array<out String>?,
                        ): DexClassVisitor? {
                            if (name != targetClass) return null
                            return object : DexClassVisitor() {
                                override fun visitMethod(accessFlags: Int, method: Method): DexMethodVisitor? {
                                    if (method.name != targetMethod) return null
                                    return object : DexMethodVisitor() {
                                        override fun visitCode() = object : DexCodeVisitor() {
                                            override fun visitTypeStmt(op: Op, a: Int, b: Int, type: String) {
                                                if (op == Op.NEW_INSTANCE) allocations += "v$a $type"
                                            }

                                            override fun visitMethodStmt(op: Op, args: IntArray, method: Method) {
                                                if (method.name == "<init>") {
                                                    constructors += "v${args[0]} ${method.owner}${method.desc}"
                                                }
                                            }

                                            override fun visitFieldStmt(op: Op, a: Int, b: Int, field: Field) {
                                                if (op == Op.SPUT_OBJECT) {
                                                    staticStores += "v$a ${field.owner}.${field.name}:${field.type}"
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    },
                    DexFileReader.SKIP_DEBUG or DexFileReader.SKIP_ANNOTATION,
                )
            }
        }
        val evidence = buildJsonObject {
            put("inputSha256", sha256(apk))
            put("method", "$targetClass->$targetMethod")
            put("newInstances", buildJsonArray { allocations.forEach { add(it) } })
            put("constructors", buildJsonArray { constructors.forEach { add(it) } })
            put("staticStores", buildJsonArray { staticStores.forEach { add(it) } })
        }
        val directory = Sb07RealExtensionFixture.repositoryRoot.resolve(".test-tmp/sb07-real-extensions/android-raw")
        directory.toFile().mkdirs()
        val proofName = when {
            singleton -> "hanabimanga-1.6.7-v-dex-proof.json"
            preferencesInitializer -> "hanabimanga-1.6.7-k0-dex-proof.json"
            else -> "hanabimanga-1.6.7-dex-proof.json"
        }
        directory.resolve(proofName).toFile().writeText(evidence.toString(), Charsets.UTF_8)
        if (singleton) {
            assertTrue(allocations.single().endsWith(" Lv;"))
            assertTrue(constructors.single().endsWith(" Ljava/lang/Object;()V"))
            assertEquals(allocations.single().substringBefore(' '), constructors.single().substringBefore(' '))
            assertEquals(listOf("v0 Lv;.a:Lv;"), staticStores)
        } else if (preferencesInitializer) {
            val allocation = allocations.single { it.endsWith(" Lk0;") }
            assertTrue(constructors.contains("${allocation.substringBefore(' ')} Ljava/lang/Object;()V"))
        } else {
            assertTrue(allocations.any { it.endsWith(" Lj0;") }, "Original DEX must prove the concrete NEW type")
            assertEquals("v2 Lj0;", allocations.first())
            assertEquals("v2 L$REFERENCE;$CONSTRUCTOR", constructors.first())
            assertEquals(1, allocations.count { it.endsWith(" Lj0;") })
        }
    }

    @Test
    fun `prepare fixed Hanabi APK bytecode for the Android parent runtime`() {
        Sb07RealExtensionFixture.isolatePreferences()
        val apk = Sb07RealExtensionFixture.artifact("hanabimanga", "apk")
        assertEquals(HANABI_APK_SHA, sha256(apk))
        DefaultDesktopArtifactAuthenticator.authenticate(apk, Sb07RealExtensionFixture.SIGNER, isApk = true)
        val directory = Sb07RealExtensionFixture.repositoryRoot
            .resolve(".test-tmp/sb07-real-extensions/android-raw").toFile().apply { mkdirs() }
        val output = File(directory, "hanabimanga-1.6.7.jar")
        val metadataFile = File(directory, "hanabimanga-1.6.7.json")
        // This is the library's raw DEX translation, not ApkToJarConverter/BytecodeEditor output.
        if (output.exists()) {
            val existing = Json.parseToJsonElement(metadataFile.readText(Charsets.UTF_8)).jsonObject
            assertEquals(sha256(apk), existing.getValue("inputSha256").jsonPrimitive.content)
            val expectedRaw = existing["unframedJarSha256"] ?: existing.getValue("rawJarSha256")
            assertEquals(expectedRaw.jsonPrimitive.content, sha256(output), "Preserve the previous raw export")
        } else {
            Dex2jar.from(apk).skipDebug().to(output.toPath())
        }
        val mainClass = ManifestClassExtractor.extractFromApk(apk)
        assertNotNull(mainClass)
        JarFile(output).use { jar ->
            assertTrue(jar.getJarEntry(requireNotNull(mainClass).replace('.', '/') + ".class") != null)
        }
        val framed = File(directory, "hanabimanga-1.6.7-frames.jar")
        computeFrames(output, framed)
        recordDexProof()
        val bridge = File(directory, "hanabimanga-1.6.7-android-jvm-bridge.jar")
        computeFrames(output, bridge, restoreDexConstruction = true)
        recordDexProof(singleton = true)
        val singletonBridge = File(directory, "hanabimanga-1.6.7-android-jvm-bridge-v2.jar")
        computeFrames(output, singletonBridge, restoreDexConstruction = true, restoreSingleton = true)
        recordDexProof(preferencesInitializer = true)
        val preferencesBridge = File(directory, "hanabimanga-1.6.7-android-jvm-bridge-v3.jar")
        computeFrames(
            output,
            preferencesBridge,
            restoreDexConstruction = true,
            restoreSingleton = true,
            restorePreferencesInitializer = true,
        )
        val manifest = buildJsonObject {
            put("apkName", apk.name)
            put("inputSha256", sha256(apk))
            put("rawJarName", preferencesBridge.name)
            put("rawJarSha256", sha256(preferencesBridge))
            put("mainClass", requireNotNull(mainClass))
            put("unframedJarName", output.name)
            put("unframedJarSha256", sha256(output))
            put("unbridgedFramesJarName", framed.name)
            put("unbridgedFramesJarSha256", sha256(framed))
            put("callbackBridgeJarName", bridge.name)
            put("callbackBridgeJarSha256", sha256(bridge))
            put("singletonBridgeJarName", singletonBridge.name)
            put("singletonBridgeJarSha256", sha256(singletonBridge))
            put("jvmAdaptation", "frames and pinned original DEX j0/v/k0 construction bridges; not an ART execution")
        }
        metadataFile.writeText(manifest.toString(), Charsets.UTF_8)
    }

    private fun computeFrames(
        input: File,
        output: File,
        restoreDexConstruction: Boolean = false,
        restoreSingleton: Boolean = false,
        restorePreferencesInitializer: Boolean = false,
    ) {
        val parentFile = requireNotNull(System.getProperty("mihon.test.androidParentClasspathFile"))
        val androidParent = File(parentFile).readText(Charsets.UTF_8)
            .split(File.pathSeparator).map { File(it).toURI().toURL() }.toTypedArray()
        // Resource lookup only: never load these classes or borrow Desktop Android stubs.
        URLClassLoader(androidParent, ClassLoader.getPlatformClassLoader()).use { hierarchy ->
            JarFile(input).use { jar ->
                val entries = jar.entries().asSequence().filterNot { it.isDirectory }.associate { entry ->
                    entry.name to jar.getInputStream(entry).use { it.readBytes() }
                }.toMutableMap()
                if (restoreDexConstruction) restorePinnedDexConstruction(entries)
                if (restoreSingleton) restorePinnedSingleton(entries)
                if (restorePreferencesInitializer) restorePinnedPreferencesInitializer(entries)
                val headers = mutableMapOf<String, ClassReader>()
                fun header(name: String): ClassReader = headers.getOrPut(name) {
                    val bytes = entries["$name.class"] ?: hierarchy.getResourceAsStream("$name.class")
                        ?.use { it.readBytes() } ?: error("Android parent hierarchy is missing $name")
                    ClassReader(bytes)
                }
                assertEquals("android/content/ContextWrapper", header("android/app/Application").superName)
                val preferenceLocation = requireNotNull(hierarchy.getResource("androidx/preference/Preference.class"))
                assertTrue(!preferenceLocation.toString().contains("app-desktop"))
                assertTrue(header("androidx/preference/Preference").interfaces.contains("java/lang/Comparable"))
                fun assignable(target: String, source: String): Boolean {
                    if (target == source || target == "java/lang/Object") return true
                    if (source.startsWith('[')) {
                        if (target in setOf("java/lang/Cloneable", "java/io/Serializable")) return true
                        return false
                    }
                    val info = header(source)
                    return info.interfaces.any { assignable(target, it) } ||
                        info.superName?.let { assignable(target, it) } == true
                }
                fun common(first: String, second: String): String {
                    if (assignable(first, second)) return first
                    if (assignable(second, first)) return second
                    if (first.startsWith('[') || second.startsWith('[')) return "java/lang/Object"
                    if ((header(first).access or header(second).access) and Opcodes.ACC_INTERFACE != 0) {
                        return "java/lang/Object"
                    }
                    var parent = header(first).superName
                    while (parent != null) {
                        if (assignable(parent, second)) return parent
                        parent = header(parent).superName
                    }
                    return "java/lang/Object"
                }
                JarOutputStream(output.outputStream()).use { destination ->
                    entries.forEach { (name, bytes) ->
                        val result = if (name.endsWith(".class")) {
                            val writer = object : ClassWriter(COMPUTE_FRAMES) {
                                override fun getCommonSuperClass(type1: String, type2: String) = common(type1, type2)
                            }
                            ClassReader(bytes).accept(writer, ClassReader.SKIP_FRAMES)
                            writer.toByteArray().also {
                                assertArrayEquals(
                                    normalizedCode(bytes),
                                    normalizedCode(it),
                                    "Frame generation must not change original instructions: $name",
                                )
                            }
                        } else {
                            bytes
                        }
                        destination.putNextEntry(JarEntry(name).apply { time = 0 })
                        destination.write(result)
                        destination.closeEntry()
                    }
                }
            }
        }
    }

    private fun restorePinnedPreferencesInitializer(entries: MutableMap<String, ByteArray>) {
        val sourceName = "keiyoushi/source/Generated.class"
        val originalSource = entries.getValue(sourceName)
        val originalInitializer = entries.getValue("k0.class")
        fun node(bytes: ByteArray) = ClassNode(Opcodes.ASM9).also {
            ClassReader(bytes).accept(it, ClassReader.SKIP_FRAMES)
        }
        fun bytes(node: ClassNode) = ClassWriter(0).also { node.accept(it) }.toByteArray()
        val source = node(originalSource)
        val initializer = node(originalInitializer)
        assertEquals("java/lang/Object", initializer.superName)
        assertTrue(initializer.interfaces.contains("kotlin/jvm/functions/Function0"))
        assertTrue(initializer.methods.none { it.name == "<init>" })
        val construct = source.methods.single { it.name == "<init>" && it.desc == "()V" }
        val instructions = construct.instructions.iterator().asSequence().filter { it.opcode >= 0 }.toList()
        val allocation = instructions.filterIsInstance<TypeInsnNode>().single {
            it.opcode == Opcodes.NEW && it.desc == "java/lang/Object"
        }
        val offset = instructions.indexOf(allocation)
        assertEquals(Opcodes.DUP, instructions[offset + 1].opcode)
        val initialize = instructions[offset + 2] as MethodInsnNode
        assertEquals(Opcodes.INVOKESPECIAL, initialize.opcode)
        assertEquals("java/lang/Object", initialize.owner)
        assertEquals("<init>", initialize.name)
        assertEquals("()V", initialize.desc)
        val lazy = instructions[offset + 3] as MethodInsnNode
        assertEquals("kotlin/LazyKt", lazy.owner)
        assertEquals("lazy", lazy.name)
        assertEquals("(Lkotlin/jvm/functions/Function0;)Lkotlin/Lazy;", lazy.desc)
        val store = instructions[offset + 4] as FieldInsnNode
        assertEquals(Opcodes.PUTFIELD, store.opcode)
        assertEquals("keiyoushi/source/Generated", store.owner)
        assertEquals("c", store.name)
        assertEquals("Lkotlin/Lazy;", store.desc)
        allocation.desc = "k0"
        initialize.owner = "k0"
        val bridge = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNTHETIC, "<init>", "()V", null, null)
        bridge.visitCode()
        bridge.visitVarInsn(Opcodes.ALOAD, 0)
        bridge.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        bridge.visitInsn(Opcodes.RETURN)
        bridge.visitMaxs(0, 0)
        bridge.visitEnd()
        initializer.methods.add(bridge)
        entries[sourceName] = bytes(source)
        entries["k0.class"] = bytes(initializer)
        allocation.desc = "java/lang/Object"
        initialize.owner = "java/lang/Object"
        initializer.methods.remove(bridge)
        assertArrayEquals(normalizedCode(originalSource), normalizedCode(bytes(source)))
        assertArrayEquals(normalizedCode(originalInitializer), normalizedCode(bytes(initializer)))
        val diff = buildJsonObject {
            put("inputSha256", HANABI_APK_SHA)
            put("method", "keiyoushi/source/Generated.<init>()V")
            put("newType", "java/lang/Object -> k0")
            put("constructorOwner", "java/lang/Object -> k0")
            put("constructorDescriptor", "()V")
            put("addedBridge", "k0.<init>: this; invokespecial Object.<init>(); return")
            put("allOtherOriginalCode", "canonical bytes unchanged")
        }
        Sb07RealExtensionFixture.repositoryRoot.resolve(
            ".test-tmp/sb07-real-extensions/android-raw/hanabimanga-1.6.7-preferences-initializer-diff.json",
        ).toFile().writeText(diff.toString(), Charsets.UTF_8)
    }

    private fun restorePinnedSingleton(entries: MutableMap<String, ByteArray>) {
        val name = "v.class"
        val original = entries.getValue(name)
        val node = ClassNode(Opcodes.ASM9).also { ClassReader(original).accept(it, ClassReader.SKIP_FRAMES) }
        assertEquals("java/lang/Object", node.superName)
        assertTrue(node.methods.none { it.name == "<init>" })
        val initialize = node.methods.single { it.name == "<clinit>" && it.desc == "()V" }
        val instructions = initialize.instructions.iterator().asSequence().filter { it.opcode >= 0 }.toList()
        assertEquals(
            listOf(Opcodes.NEW, Opcodes.DUP, Opcodes.INVOKESPECIAL, Opcodes.PUTSTATIC, Opcodes.RETURN),
            instructions.map { it.opcode },
        )
        val allocation = instructions[0] as TypeInsnNode
        val constructor = instructions[2] as MethodInsnNode
        val store = instructions[3] as FieldInsnNode
        assertEquals("java/lang/Object", allocation.desc)
        assertEquals("java/lang/Object", constructor.owner)
        assertEquals("<init>", constructor.name)
        assertEquals("()V", constructor.desc)
        assertEquals("v", store.owner)
        assertEquals("a", store.name)
        assertEquals("Lv;", store.desc)
        allocation.desc = "v"
        constructor.owner = "v"
        val bridge = MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNTHETIC, "<init>", "()V", null, null)
        bridge.visitCode()
        bridge.visitVarInsn(Opcodes.ALOAD, 0)
        bridge.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        bridge.visitInsn(Opcodes.RETURN)
        bridge.visitMaxs(0, 0)
        bridge.visitEnd()
        node.methods.add(bridge)
        entries[name] = ClassWriter(0).also { node.accept(it) }.toByteArray()
        allocation.desc = "java/lang/Object"
        constructor.owner = "java/lang/Object"
        node.methods.remove(bridge)
        assertArrayEquals(
            normalizedCode(original),
            normalizedCode(
                ClassWriter(0).also {
                    node.accept(it)
                }.toByteArray(),
            ),
        )
        val diff = buildJsonObject {
            put("inputSha256", HANABI_APK_SHA)
            put("originalDexRegister", "v0")
            put("method", "v.<clinit>")
            put("newType", "java/lang/Object -> v")
            put("constructorOwner", "java/lang/Object -> v")
            put("constructorDescriptor", "()V")
            put("addedBridge", "v.<init>: this; invokespecial Object.<init>(); return")
            put("allOtherOriginalCode", "canonical bytes unchanged")
        }
        Sb07RealExtensionFixture.repositoryRoot.resolve(
            ".test-tmp/sb07-real-extensions/android-raw/hanabimanga-1.6.7-singleton-diff.json",
        ).toFile().writeText(diff.toString(), Charsets.UTF_8)
    }

    private fun restorePinnedDexConstruction(entries: MutableMap<String, ByteArray>) {
        val sourceName = "keiyoushi/source/Generated.class"
        val callbackName = "j0.class"
        val originalSource = entries.getValue(sourceName)
        val originalCallback = entries.getValue(callbackName)
        fun node(bytes: ByteArray) = ClassNode(Opcodes.ASM9).also {
            ClassReader(bytes).accept(it, ClassReader.SKIP_FRAMES)
        }
        fun bytes(node: ClassNode) = ClassWriter(0).also { node.accept(it) }.toByteArray()
        val source = node(originalSource)
        val callback = node(originalCallback)
        assertEquals(REFERENCE, callback.superName)
        assertTrue(callback.methods.none { it.name == "<init>" }, "Only the DEX-erased constructor is permitted")
        val setup = source.methods.single {
            it.name == "setupPreferenceScreen" && it.desc == "(Landroidx/preference/PreferenceScreen;)V"
        }
        val allocation = setup.instructions.iterator().asSequence().filterIsInstance<TypeInsnNode>().single {
            it.opcode == Opcodes.NEW && it.desc == REFERENCE
        }
        val initialize = setup.instructions.iterator().asSequence().filterIsInstance<MethodInsnNode>().single {
            it.opcode == Opcodes.INVOKESPECIAL && it.owner == REFERENCE &&
                it.name == "<init>" && it.desc == CONSTRUCTOR
        }
        allocation.desc = "j0"
        initialize.owner = "j0"
        val bridge =
            MethodNode(Opcodes.ASM9, Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNTHETIC, "<init>", CONSTRUCTOR, null, null)
        bridge.visitCode()
        bridge.visitVarInsn(Opcodes.ALOAD, 0)
        var local = 1
        Type.getArgumentTypes(CONSTRUCTOR).forEach { argument ->
            bridge.visitVarInsn(argument.getOpcode(Opcodes.ILOAD), local)
            local += argument.size
        }
        bridge.visitMethodInsn(Opcodes.INVOKESPECIAL, REFERENCE, "<init>", CONSTRUCTOR, false)
        bridge.visitInsn(Opcodes.RETURN)
        bridge.visitMaxs(0, 0)
        bridge.visitEnd()
        callback.methods.add(bridge)
        entries[sourceName] = bytes(source)
        entries[callbackName] = bytes(callback)
        // Undo precisely the permitted translation and compare every original method/constant/type/call.
        allocation.desc = REFERENCE
        initialize.owner = REFERENCE
        callback.methods.remove(bridge)
        assertArrayEquals(normalizedCode(originalSource), normalizedCode(bytes(source)))
        assertArrayEquals(normalizedCode(originalCallback), normalizedCode(bytes(callback)))
        val diff = buildJsonObject {
            put("inputSha256", HANABI_APK_SHA)
            put("originalDexRegister", "v2")
            put("method", "keiyoushi/source/Generated.setupPreferenceScreen")
            put("newType", "$REFERENCE -> j0")
            put("constructorOwner", "$REFERENCE -> j0")
            put("constructorDescriptor", CONSTRUCTOR)
            put(
                "addedBridge",
                "j0.<init>: this; load each original argument; invokespecial original super ctor; return",
            )
            put("allOtherOriginalCode", "canonical bytes unchanged")
        }
        Sb07RealExtensionFixture.repositoryRoot.resolve(
            ".test-tmp/sb07-real-extensions/android-raw/hanabimanga-1.6.7-construction-diff.json",
        ).toFile().writeText(diff.toString(), Charsets.UTF_8)
    }

    private fun normalizedCode(bytes: ByteArray): ByteArray {
        val writer = ClassWriter(0)
        val visitor = object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor {
                val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                return object : MethodVisitor(Opcodes.ASM9, method) {
                    override fun visitMaxs(maxStack: Int, maxLocals: Int) = super.visitMaxs(0, 0)
                }
            }
        }
        ClassReader(bytes).accept(visitor, ClassReader.SKIP_FRAMES or ClassReader.SKIP_DEBUG)
        return writer.toByteArray()
    }

    private fun sha256(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val HANABI_APK_SHA = "0e6e9e58e40add19002d1927f986f14b5f014076eb4c265966be98e0dabaf32f"
        const val REFERENCE = "kotlin/jvm/internal/FunctionReferenceImpl"
        const val CONSTRUCTOR = "(ILjava/lang/Object;Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V"
    }
}

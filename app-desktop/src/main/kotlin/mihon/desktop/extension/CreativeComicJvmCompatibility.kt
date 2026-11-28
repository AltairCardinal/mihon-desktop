package mihon.desktop.extension

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.jar.JarFile

/** Fixed CCC 1.6.4 compatibility, applied in memory after the loader authenticates the installed artifact. */
internal object CreativeComicJvmCompatibility {
    const val CLASS_NAME = "eu.kanade.tachiyomi.a.a.a.m"
    private const val CLASS_ENTRY = "eu/kanade/tachiyomi/a/a/a/m.class"
    private const val TOKEN_METHOD_DESCRIPTOR = "(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
    private const val ORIGINAL_READ_DESCRIPTOR =
        "(Ljava/lang/String;Ljava/lang/String;Leu/kanade/tachiyomi/a/a/a/w;)Ljava/lang/Object;"
    private const val BRIDGE_DESCRIPTOR =
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
    private const val REQUEST_METHOD_DESCRIPTOR =
        "(Leu/kanade/tachiyomi/a/a/a/m;Lokhttp3/Interceptor\$Chain;)Lokhttp3/Response;"
    private const val STORAGE_BRIDGE = "mihon/desktop/extension/CreativeComicBrowserStorage"
    private const val ORIGINAL_JAR_SHA256 = "076e6e8ad393ca675baa7b8a797e3dfcedb15e11db21fa3f20f87b889f2f1976"
    private const val ORIGINAL_LOGICAL_SHA256 = "cca3def9e5151be9f4b5e65d12a7fc5707bef3df49ec20e4fc6306896a194dc5"
    private const val PAGE_ADAPTED_LOGICAL_SHA256 = "f38bfe25dd6768e60240d0fe19dc04cf5f02bdf4e3904143bada2b23d469412f"

    fun resolve(file: File): ByteArray? = try {
        if (file.length() !in 1..2_097_152) {
            null
        } else {
            val archive = file.inputStream().use { it.readNBytes(2_097_153) }
            require(archive.size <= 2_097_152)
            val archiveHash = sha256(archive)
            val original = archiveHash == ORIGINAL_JAR_SHA256
            val entries = mutableMapOf<String, ByteArray>()
            var expandedBytes = 0L
            // Use the same central-directory interpretation as URLClassLoader, under the install window.
            JarFile(file).use { jar ->
                val directory = jar.entries()
                while (directory.hasMoreElements()) {
                    val entry = directory.nextElement()
                    require(entries.size < 4096 && entry.name.length <= 512 && entry.name !in entries)
                    val bytes = jar.getInputStream(entry).use { it.readNBytes(1_048_577) }
                    require(bytes.size <= 1_048_576)
                    expandedBytes += bytes.size
                    require(expandedBytes <= 16_777_216)
                    entries[entry.name] = bytes
                }
            }
            val after = file.inputStream().use { it.readNBytes(2_097_153) }
            require(after.size <= 2_097_152 && sha256(after) == archiveHash)
            if (!original && entries.keys.any(::signatureMetadata)) {
                null
            } else {
                val digest = MessageDigest.getInstance("SHA-256")
                DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
                    output.write("mihon-ccc-jvm-logical-v1\u0000".toByteArray(Charsets.UTF_8))
                    entries.toSortedMap().forEach { (entryName, bytes) ->
                        if (!signatureMetadata(entryName)) {
                            val name = entryName.toByteArray(Charsets.UTF_8)
                            output.writeInt(name.size)
                            output.write(name)
                            output.writeLong(bytes.size.toLong())
                            output.write(bytes)
                        }
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                val expected = if (original) ORIGINAL_LOGICAL_SHA256 else PAGE_ADAPTED_LOGICAL_SHA256
                if (hash == expected) entries[CLASS_ENTRY]?.let(::adaptMaterialAccess) else null
            }
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun adaptMaterialAccess(bytes: ByteArray): ByteArray {
        val source = ClassNode(Opcodes.ASM9)
        ClassReader(bytes).accept(source, 0)
        require(source.name == CLASS_NAME.replace('.', '/'))
        adaptTokenRead(source)
        val request = source.methods.single { it.name == "a" && it.desc == REQUEST_METHOD_DESCRIPTOR }
        require(request.access and Opcodes.ACC_STATIC != 0)
        require(
            request.instructions.filterIsInstance<MethodInsnNode>().count {
                it.opcode == Opcodes.INVOKEINTERFACE && it.owner == "okhttp3/Interceptor\$Chain" && it.name == "proceed"
            } == 1,
        )
        request.instructions.insert(
            InsnList().apply {
                add(VarInsnNode(Opcodes.ALOAD, 0))
                add(
                    MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        STORAGE_BRIDGE,
                        "requireRequestAccess",
                        "(Ljava/lang/Object;)V",
                    ),
                )
            },
        )
        val builder = source.methods.single {
            it.name == "a" && it.desc == "(Lokhttp3/OkHttpClient\$Builder;)Lokhttp3/OkHttpClient\$Builder;"
        }
        val result = builder.instructions.single { it.opcode == Opcodes.ARETURN }
        builder.instructions.insertBefore(
            result,
            InsnList().apply {
                add(InsnNode(Opcodes.DUP))
                add(VarInsnNode(Opcodes.ALOAD, 0))
                add(
                    MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        STORAGE_BRIDGE,
                        "installRequestGate",
                        "(Lokhttp3/OkHttpClient\$Builder;Ljava/lang/Object;)V",
                        false,
                    ),
                )
            },
        )
        builder.maxStack = maxOf(builder.maxStack, 3)
        return ClassWriter(0).also(source::accept).toByteArray()
    }

    private fun adaptTokenRead(source: ClassNode) {
        val target = source.methods.single { it.name == "a" && it.desc == TOKEN_METHOD_DESCRIPTOR }
        require(target.access and (Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC) == Opcodes.ACC_PRIVATE)
        require(
            target.instructions.filterIsInstance<MethodInsnNode>().count {
                it.opcode == Opcodes.INVOKESTATIC && it.owner == "keiyoushi/b/l" && it.name == "a" &&
                    it.desc == ORIGINAL_READ_DESCRIPTOR && !it.itf
            } == 1,
        )
        target.instructions.clear()
        target.tryCatchBlocks.clear()
        target.localVariables?.clear()
        target.visibleLocalVariableAnnotations?.clear()
        target.invisibleLocalVariableAnnotations?.clear()
        target.instructions.add(LdcInsnNode("https://www.creative-comic.tw/"))
        target.instructions.add(LdcInsnNode("accessToken"))
        target.instructions.add(VarInsnNode(Opcodes.ALOAD, 0))
        target.instructions.add(VarInsnNode(Opcodes.ALOAD, 1))
        target.instructions.add(
            MethodInsnNode(
                Opcodes.INVOKESTATIC,
                STORAGE_BRIDGE,
                "read",
                BRIDGE_DESCRIPTOR,
                false,
            ),
        )
        target.instructions.add(InsnNode(Opcodes.ARETURN))
        target.maxLocals = 2
        target.maxStack = 4
    }

    private fun signatureMetadata(name: String): Boolean {
        val value = name.uppercase()
        if (value == "META-INF/MANIFEST.MF") return true
        if (!value.startsWith("META-INF/")) return false
        val file = value.substringAfterLast('/')
        return file.startsWith("SIG-") || file.endsWith(".SF") || file.endsWith(".RSA") ||
            file.endsWith(".DSA") || file.endsWith(".EC")
    }
}

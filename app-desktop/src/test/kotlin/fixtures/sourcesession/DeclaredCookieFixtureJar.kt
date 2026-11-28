package fixtures.sourcesession

import jdk.security.jarsigner.JarSigner
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile

/** Authenticated artifact reused by the SID and confirmed sign-out production wiring tests. */
fun signedCookieFixture(directory: File): Pair<File, String> {
    val raw = File(directory, "fixture-unsigned.jar")
    JarOutputStream(raw.outputStream()).use { output ->
        val name = DeclaredCookieFixtureSource::class.java.name.replace('.', '/') + ".class"
        output.putNextEntry(JarEntry(name))
        DeclaredCookieFixtureSource::class.java.classLoader.getResourceAsStream(name)!!.use { it.copyTo(output) }
        output.closeEntry()
        output.putNextEntry(JarEntry("META-INF/services/eu.kanade.tachiyomi.source.Source"))
        output.write(DeclaredCookieFixtureSource::class.java.name.encodeToByteArray())
        output.closeEntry()
    }
    val store = KeyStore.getInstance("PKCS12").apply {
        DeclaredCookieFixtureSource::class.java.getResourceAsStream(
            "/extensions/real/sb07-loopback-fixture.p12",
        )!!.use { load(it, "sb07-public-test-fixture".toCharArray()) }
    }
    val entry = store.getEntry("fixture", KeyStore.PasswordProtection("sb07-public-test-fixture".toCharArray()))
        as KeyStore.PrivateKeyEntry
    val signed = File(directory, "fixture-signed.jar")
    ZipFile(raw).use { zip -> signed.outputStream().use { JarSigner.Builder(entry).build().sign(zip, it) } }
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(entry.certificate.encoded).joinToString("") {
        "%02x".format(it)
    }
    return signed to fingerprint
}

package mihon.domain.sync.session

import mihon.domain.sync.crypto.SyncAeadCiphertext
import mihon.domain.sync.crypto.SyncAeadEngine
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSecret
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class AndroidAuthSessionProtocolTest : AuthSessionProtocolContract() {
    override fun aeadEngine(): SyncAeadEngine = JcaAesGcmEngine()

    private class JcaAesGcmEngine : SyncAeadEngine {
        private val random = SecureRandom()

        override fun sha256(value: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(value)

        override fun encrypt(secret: SyncSecret, plaintext: ByteArray, aad: ByteArray): SyncAeadCiphertext {
            val nonce = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(secret.bytes, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            return SyncAeadCiphertext(nonce + cipher.doFinal(plaintext))
        }

        override fun decrypt(secret: SyncSecret, ciphertext: SyncAeadCiphertext, aad: ByteArray): ByteArray {
            val raw = ciphertext.bytes
            val nonce = raw.copyOfRange(0, 12)
            val body = raw.copyOfRange(12, raw.size)
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(secret.bytes, "AES"), GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad)
                cipher.doFinal(body)
            } catch (e: Exception) {
                throw SyncCryptoException("AES-GCM decryption failed", e)
            }
        }
    }
}

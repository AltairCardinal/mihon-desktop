package mihon.domain.sync.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.util.Base64

/** The original plugin's one portable preference. Server identity proof is required separately. */
object ZaimanhuaAccessTokenContract {
    const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.zaimanhua"
    const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
    const val SOURCE_ID = 524579092615598717L
    const val VERSION_CODE = 106002L
    const val TOKEN_KEY = "TOKEN"
    const val TOKEN_ORIGIN = "https://v4api.zaimanhua.com:443"
    const val ACCOUNT_ORIGIN = "https://account-api.zaimanhua.com:443"
    const val HOST = "v4api.zaimanhua.com"
    val ADAPTER = SourceSessionAdapterIdentity("zaimanhua.access-token", 1)
    val ORIGINS = setOf(TOKEN_ORIGIN, ACCOUNT_ORIGIN)

    class Claims internal constructor(
        private val userId: String,
        val expiresAtMillis: Long,
        val notBeforeMillis: Long,
    ) {
        val account = SourceSessionAccountIdentity.Known("zmh-uid-${digest(listOf(userId))}")
        fun matchesUserId(value: String) = value == userId
        fun activeAt(nowMillis: Long) = nowMillis >= notBeforeMillis && nowMillis < expiresAtMillis
        override fun toString() = "ZaimanhuaTokenClaims(<redacted>)"
    }

    fun owns(identity: SourceSessionSourceIdentity): Boolean = identity.sourceId == SOURCE_ID &&
        identity.ownerPackage == PACKAGE && identity.signerSha256 == SIGNER

    fun supportsVersion(code: Long?): Boolean = code == VERSION_CODE || code == 106003L

    fun matchesVersion(code: Long?, name: String?): Boolean =
        (code == VERSION_CODE && name == "1.6.2") || (code == 106003L && name == "1.6.3")

    fun allowsSourceLoad(
        packageName: String,
        versionCode: Long?,
        signer: String?,
        pending: Boolean,
        knownArtifact: Boolean,
    ): Boolean = packageName != PACKAGE || !pending ||
        (knownArtifact && supportsVersion(versionCode) && signer == SIGNER)

    fun canonicalScopeKey(): String = "declared-zmh-token-v1:" + digest(
        listOf(PACKAGE, SIGNER, SOURCE_ID.toString(), VERSION_CODE.toString(), TOKEN_ORIGIN, TOKEN_KEY),
    )

    fun decode(value: String): Claims? {
        if (value.length !in 1..8192 || value.any { it !in TOKEN_CHARACTERS && it != '.' }) return null
        val segments = value.split('.')
        if (segments.size != 3 || segments.any(String::isEmpty)) return null
        return try {
            val payload = Json.parseToJsonElement(
                Base64.getUrlDecoder().decode(segments[1]).decodeToString(throwOnInvalidSequence = true),
            ) as? JsonObject ?: return null
            val uid = (payload["uid"] as? JsonPrimitive)
                ?.takeIf { it.isString || it.content.toLongOrNull() != null }?.content
                ?.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) } ?: return null
            val expiry = integerSeconds(payload["exp"] as? JsonPrimitive) ?: return null
            val notBefore = payload["nbf"]?.let { integerSeconds(it as? JsonPrimitive) ?: return null } ?: 0L
            Claims(uid, expiry, notBefore)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    fun rawMaterial(value: String): AuthMaterialItem = AuthMaterialItem(
        kind = AuthMaterialKind.ACCESS_TOKEN,
        name = TOKEN_KEY,
        value = value,
        domain = HOST,
        hostOnly = true,
        path = "/",
        expiresAtMillis = decode(value)?.expiresAtMillis,
        secure = true,
        origin = TOKEN_ORIGIN,
    )

    fun accepts(material: AuthMaterialItem, nowMillis: Long): Claims? {
        if (material.kind != AuthMaterialKind.ACCESS_TOKEN || material.name != TOKEN_KEY || material.domain != HOST ||
            !material.hostOnly || material.path != "/" || !material.secure || material.httpOnly ||
            material.sameSite != "UNSPECIFIED" || material.origin != TOKEN_ORIGIN
        ) {
            return null
        }
        return decode(material.value)?.takeIf {
            it.activeAt(nowMillis) && it.expiresAtMillis == material.expiresAtMillis
        }
    }

    private fun integerSeconds(value: JsonPrimitive?): Long? {
        if (value == null || value.isString) return null
        return value.content.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.times(1000)
    }

    private fun digest(values: List<String>): String = MessageDigest.getInstance("SHA-256")
        .digest(values.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private val TOKEN_CHARACTERS = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('-', '_')).toSet()
}

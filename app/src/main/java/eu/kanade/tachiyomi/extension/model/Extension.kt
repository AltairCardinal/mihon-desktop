package eu.kanade.tachiyomi.extension.model

import android.graphics.drawable.Drawable
import eu.kanade.tachiyomi.source.Source
import mihon.domain.extension.model.EXTENSION_LIB_VERSION_MAX
import mihon.domain.extension.model.EXTENSION_LIB_VERSION_MIN
import mihon.domain.extension.model.ExtensionCompatibility
import mihon.domain.extension.model.isSupportedExtensionLibVersion
import tachiyomi.domain.source.model.StubSource

sealed class Extension {

    abstract val name: String
    abstract val pkgName: String
    abstract val versionName: String
    abstract val versionCode: Long
    abstract val libVersion: Double
    abstract val lang: String?
    abstract val isNsfw: Boolean

    data class Installed(
        override val name: String,
        override val pkgName: String,
        override val versionName: String,
        override val versionCode: Long,
        override val libVersion: Double,
        override val lang: String,
        override val isNsfw: Boolean,
        val pkgFactory: String?,
        val sources: List<Source>,
        val icon: Drawable?,
        val hasUpdate: Boolean = false,
        val isObsolete: Boolean = false,
        val isShared: Boolean,
        val repoUrl: String? = null,
        val availableCompatibility: ExtensionCompatibility? = null,
        /** Prepared only by the current management projection; source objects remain unchanged. */
        val presentationSources: List<mihon.domain.extension.presentation.ExtensionPresentationSource>? = null,
        /** Current APK certificate captured by the authenticated loader that created these source instances. */
        val authenticatedSignerSha256: String? = null,
        /** Metadata copies retain the load identity, while an actual reload receives a new identity. */
        val sourceSessionLoadId: String = java.util.UUID.randomUUID().toString(),
        val sourceSessionArtifactPath: String? = null,
        val sourceSessionArtifactLength: Long = 0L,
        val sourceSessionArtifactModifiedAt: Long = 0L,
    ) : Extension()

    data class Available(
        override val name: String,
        override val pkgName: String,
        override val versionName: String,
        override val versionCode: Long,
        override val libVersion: Double,
        override val lang: String,
        override val isNsfw: Boolean,
        val sources: List<Source>,
        val apkName: String,
        val iconUrl: String,
        val repoUrl: String,
        val repoName: String = repoUrl,
        val repoFingerprint: String = "",
        val declaredSha256: String? = null,
        val downloadUrl: String = "$repoUrl/apk/$apkName",
    ) : Extension() {

        val compatibility: ExtensionCompatibility
            get() = if (isSupportedExtensionLibVersion(libVersion)) {
                ExtensionCompatibility.Compatible
            } else {
                ExtensionCompatibility.UnsupportedLib(
                    libVersion,
                    EXTENSION_LIB_VERSION_MIN,
                    EXTENSION_LIB_VERSION_MAX,
                )
            }

        data class Source(
            val id: Long,
            val lang: String,
            val name: String,
            val baseUrl: String,
        ) {
            fun toStubSource(): StubSource {
                return StubSource(
                    id = this.id,
                    lang = this.lang,
                    name = this.name,
                )
            }
        }
    }

    data class Untrusted(
        override val name: String,
        override val pkgName: String,
        override val versionName: String,
        override val versionCode: Long,
        override val libVersion: Double,
        val signatureHash: String,
        override val lang: String? = null,
        override val isNsfw: Boolean = false,
    ) : Extension()
}

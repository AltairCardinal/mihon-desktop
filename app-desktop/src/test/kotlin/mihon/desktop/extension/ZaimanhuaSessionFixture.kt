package mihon.desktop.extension

import eu.kanade.tachiyomi.source.online.HttpSource
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File
import java.security.MessageDigest

internal suspend fun withSignedZaimanhuaSessionFixture(
    directory: File,
    version: String = "1.6.2",
    block: suspend (DesktopExtensionManager, HttpSource) -> Unit,
) {
    val archive = Sb07RealExtensionFixture.artifact("zaimanhua", version = version)
    DesktopExtensionManager(
        loader = DesktopExtensionLoader(directory),
        artifactProvider = { _, destination -> archive.copyTo(destination, overwrite = true) },
    ).use { manager ->
        val artifact = ExtensionArtifact(
            name = "再漫画",
            packageName = "eu.kanade.tachiyomi.extension.zh.zaimanhua",
            versionCode = 106000L + version.substringAfterLast('.').toLong(),
            versionName = version,
            language = "zh",
            isNsfw = false,
            sources = listOf(
                ExtensionSourceDescriptor(524579092615598717L, "zh", "再漫画", "https://www.zaimanhua.com"),
            ),
            repository = RepositoryIdentity(
                "https://fixture.invalid/repo",
                "Fixture",
                Sb07RealExtensionFixture.SIGNER,
            ),
            downloadUrl = "https://fixture.invalid/zaimanhua.jar",
            iconUrl = "",
            declaredSha256 = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
                .joinToString("") { "%02x".format(it) },
        )
        assertTrue(manager.installExtension(artifact) is ExtensionInstallState.Installed)
        val source = manager.getInstalledSources().filterIsInstance<HttpSource>().single()
        assertTrue(manager.sourceSessionTrust(source).trusted)
        block(manager, source)
    }
}

package mihon.data.sync

import eu.kanade.tachiyomi.network.LocalCookieChanges
import kotlinx.coroutines.runBlocking
import mihon.data.sync.runtime.SourceSessionExchangeLease
import mihon.data.sync.session.CreativeComicAccessAuthority
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccessSessionPort
import mihon.data.sync.session.CreativeComicAccessSnapshot
import mihon.data.sync.session.CreativeComicVerifiedAccess
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionApplyPermit
import mihon.data.sync.session.PlatformSessionApplyPreimage
import mihon.data.sync.session.PlatformSessionCapture
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionPolicyStamp
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mihon.domain.sync.session.SourceSessionSourceTrust
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Base64

class CreativeComicAccessSessionPortTest {
    @Test
    fun `an access token cannot use an unrelated account from the encrypted record`() = runBlocking<Unit> {
        val now = 1_800_000_000_000L
        val authority = object : CreativeComicAccessAuthority {
            override val trust = SourceSessionSourceTrust(
                SourceSessionSourceIdentity(Contract.SOURCE_ID, Contract.PACKAGE, Contract.SIGNER),
                true,
                "fixed-test-registration",
                Contract.VERSION_CODE,
            )

            override suspend fun snapshot() = CreativeComicAccessSnapshot(null, 1)

            override suspend fun replace(
                expected: CreativeComicAccessSnapshot,
                target: CreativeComicVerifiedAccess?,
                permit: PlatformSessionApplyPermit?,
                current: () -> Boolean,
            ): PlatformSessionApplyOutcome = error("Mismatched account must be rejected before the local write")
        }
        var accountRequests = 0
        val port = CreativeComicAccessSessionPort(
            registration = { authority },
            client = {
                accountRequests++
                error("Mismatched account must not reach account proof")
            },
            changes = LocalCookieChanges(),
            clock = { now },
            processEpoch = "fixed-test-process",
        )
        val candidate = port.candidates("fixture", 1).single()
        val before = PlatformSessionApplyPreimage(
            PlatformSessionCapture(
                Contract.SCOPE_KEY,
                Contract.HOST,
                SourceSessionAccountIdentity.Unknown,
                1,
                false,
                emptyList(),
            ),
        )
        val material = AuthMaterialItem(
            kind = AuthMaterialKind.ACCESS_TOKEN,
            name = Contract.TOKEN_KEY,
            value = listOf("{}", """{"sub":"test-account","exp":1800000060}""", "sample-signature").joinToString(".") {
                Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray())
            },
            domain = Contract.HOST,
            hostOnly = true,
            path = "/",
            expiresAtMillis = now + 60_000,
            secure = true,
            origin = Contract.ORIGIN,
        )
        val permit = PlatformSessionApplyPermit(
            1,
            SourceSessionExchangeLease(SourceSessionPolicyStamp("test-record")) { _, _ -> true },
            null,
            SourceSessionAccountIdentity.Known("another-account"),
        )
        assertEquals(
            PlatformSessionApplyOutcome.NeedsAdapter,
            port.applyGroup(candidate, emptyList(), listOf(material), before, false, permit),
        )
        assertEquals(0, accountRequests)
        assertEquals(null, authority.snapshot().token)
    }
}

private typealias Contract = CreativeComicAccessContract

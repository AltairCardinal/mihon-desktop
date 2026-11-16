package mihon.domain.sync.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

abstract class SourceSessionSyncContract {
    private val owner = SourceSessionSourceIdentity(12, "fixture.source", "a".repeat(64))
    private val alias = owner.copy(sourceId = 13)
    private val origin = "https://reader.example.test:443"
    private fun scope(
        account: SourceSessionAccountIdentity = SourceSessionAccountIdentity.Known("account-a"),
        members: Set<SourceSessionSourceIdentity> = setOf(owner),
        complete: Boolean = true,
    ) = SourceSessionScope(
        owner,
        SourceSessionAdapterIdentity("fixture", 1),
        setOf(origin),
        members,
        complete,
        account,
        "epoch",
    )

    private fun input(scope: SourceSessionScope = scope()) = SourceSessionPolicyInput(
        scope, SourceSessionPolicyStamp("revision"), true, emptyMap(), true, true, true, scope.sharingSources, true,
    )
    private fun cookie(id: String = "cookie") = SourceSessionMaterialMetadata(
        id,
        SourceSessionMaterialKind.PERSISTENT_COOKIE,
        origin,
        "login",
        attributesComplete = true,
    )
    private fun result(
        material: SourceSessionMaterialMetadata,
        declaration: SourceSessionPortabilityDeclaration =
            SourceSessionPortabilityDeclaration(),
    ) = SourceSessionPortability.evaluate(scope(), listOf(material), declaration)

    @Test
    fun `origin normalization rejects paths credentials and non http schemes`() {
        assertEquals(origin, SourceSessionScope.canonicalOrigin("HTTPS://READER.example.test/"))
        listOf("https://user:secret@reader.example.test", "https://reader.example.test/path", "file:///tmp/x").forEach {
            assertNull(SourceSessionScope.canonicalOrigin(it))
        }
    }

    @Test
    fun `scope validates ownership and complete alias membership with defensive copies`() {
        assertNull(scope().problem())
        assertNotNull(
            SourceSessionScope(
                owner.copy(signerSha256 = "bad"),
                SourceSessionAdapterIdentity("fixture", 1),
                setOf(origin),
                localEpoch = "epoch",
            ).problem(),
        )
        assertNotNull(scope(members = setOf(alias)).problem())
        assertNotNull(scope(complete = false).problem())
        assertNotNull(
            SourceSessionScope(
                owner,
                SourceSessionAdapterIdentity("fixture", 1),
                setOf(origin),
                localEpoch = "epoch",
            ).problem(),
            "Completeness must be explicitly declared by the adapter",
        )
        val origins = mutableSetOf(origin)
        val captured =
            SourceSessionScope(owner, SourceSessionAdapterIdentity("fixture", 1), origins, localEpoch = "epoch")
        origins.clear()
        assertEquals(setOf(origin), captured.origins)
    }

    @Test
    fun `requested values remain distinct from every typed effective blocker`() {
        val ready = input()
        val cases = listOf(
            ready.copy(requestedGlobal = false) to SourceSessionEffectiveState.PAUSED,
            ready.copy(connected = false) to SourceSessionEffectiveState.NOT_CONNECTED,
            ready.copy(passwordProtected = false) to SourceSessionEffectiveState.REQUIRES_PROTECTION,
            ready.copy(unlocked = false) to SourceSessionEffectiveState.LOCKED,
            ready.copy(trustedSources = emptySet()) to SourceSessionEffectiveState.UNTRUSTED_SOURCE,
            ready.copy(adapterSupported = false) to SourceSessionEffectiveState.UNSUPPORTED,
            ready.copy(scopeConflict = true) to SourceSessionEffectiveState.CONFLICT,
            ready.copy(repairPending = true) to SourceSessionEffectiveState.REPAIR_REQUIRED,
        )
        cases.forEach { (facts, expected) ->
            val evaluated = SourceSessionSyncPolicy.evaluate(facts)
            assertEquals(expected, evaluated.state)
            assertFalse(evaluated.effective)
            assertEquals(facts.stamp, evaluated.stamp)
        }
        assertTrue(ready.requestedGlobal)
        assertTrue(SourceSessionSyncPolicy.evaluate(ready).effective)
    }

    @Test
    fun `any registered alias opt out blocks publish and apply`() {
        val facts = input(scope(members = setOf(owner, alias))).copy(requestedSources = mapOf(alias to false))
        SourceSessionDirection.entries.forEach {
            assertEquals(
                SourceSessionEffectiveState.PAUSED,
                SourceSessionSyncPolicy.evaluate(facts.copy(direction = it)).state,
            )
        }
    }

    @Test
    fun `unknown or different account cannot overwrite an existing session without confirmation`() {
        val facts = input().copy(direction = SourceSessionDirection.APPLY)
        assertTrue(SourceSessionSyncPolicy.evaluate(facts).effective)
        assertTrue(SourceSessionSyncPolicy.evaluate(facts.copy(existingAccount = facts.scope.account)).effective)
        listOf(SourceSessionAccountIdentity.Unknown, SourceSessionAccountIdentity.Known("different")).forEach {
            assertEquals(
                SourceSessionEffectiveState.CONFLICT,
                SourceSessionSyncPolicy.evaluate(facts.copy(existingAccount = it)).state,
            )
        }
        assertEquals(
            SourceSessionEffectiveState.CONFLICT,
            SourceSessionSyncPolicy.evaluate(
                input(scope(account = SourceSessionAccountIdentity.Unknown)).copy(
                    direction = SourceSessionDirection.APPLY,
                    existingAccount = SourceSessionAccountIdentity.Known("known"),
                ),
            ).state,
        )
    }

    @Test
    fun `complete first party persistent cookies are portable and incomplete cookies need adapter`() {
        assertTrue(result(cookie()) is SourceSessionPortabilityResult.Portable)
        assertTrue(result(cookie().copy(attributesComplete = false)) is SourceSessionPortabilityResult.NeedsAdapter)
        assertTrue(result(cookie().copy(sameSiteKnown = false)) is SourceSessionPortabilityResult.NeedsAdapter)
        assertTrue(result(cookie().copy(partitioned = true)) is SourceSessionPortabilityResult.NeedsAdapter)
    }

    @Test
    fun `bound clearance third party and unknown partition stay local`() {
        listOf(
            cookie().copy(key = "cf_clearance"),
            cookie().copy(knownDeviceBound = true),
            cookie().copy(firstParty = false),
            cookie().copy(partitionKnown = false),
        ).forEach {
            assertTrue(result(it) is SourceSessionPortabilityResult.LocalOnly)
        }
    }

    @Test
    fun `session transfer requires bounded reliable ephemeral storage without claiming sender liveness`() {
        val session = cookie().copy(kind = SourceSessionMaterialKind.SESSION_COOKIE)
        assertTrue(result(session) is SourceSessionPortabilityResult.LocalOnly)
        val window = SourceSessionEphemeralWindow("sender-process", 100, 300100, 101, true, true)
        val declared = SourceSessionPortabilityDeclaration(sessionTransfer = window)
        assertTrue(result(session, declared) is SourceSessionPortabilityResult.Portable)
        listOf(
            window.copy(receiveByMillis = 300101),
            window.copy(nowMillis = 300100),
            window.copy(nowMillis = 99),
            window.copy(nonPersistentReceiver = false),
            window.copy(reliableClock = false),
            window.copy(senderProcessSessionId = ""),
        ).forEach {
            assertTrue(result(session, declared.copy(sessionTransfer = it)) is SourceSessionPortabilityResult.LocalOnly)
        }
    }

    @Test
    fun `storage and access tokens require explicit origin keys account and expiry validation`() {
        val storage = cookie().copy(
            kind = SourceSessionMaterialKind.STORAGE,
            key = "access",
            declared = true,
            accountValidated = true,
            expiryValidated = true,
        )
        assertTrue(result(storage) is SourceSessionPortabilityResult.NeedsAdapter)
        val declaration = SourceSessionPortabilityDeclaration(declaredStorage = mapOf(origin to setOf("access")))
        assertTrue(result(storage, declaration) is SourceSessionPortabilityResult.Portable)
        assertTrue(
            result(storage.copy(expiryValidated = false), declaration) is SourceSessionPortabilityResult.NeedsAdapter,
        )
        assertTrue(
            result(
                storage.copy(origin = "https://foreign.test:443"),
                declaration,
            ) is SourceSessionPortabilityResult.NeedsAdapter,
        )
        val access = storage.copy(kind = SourceSessionMaterialKind.ACCESS_TOKEN)
        assertTrue(result(access) is SourceSessionPortabilityResult.NeedsAdapter)
        assertTrue(result(access, declaration) is SourceSessionPortabilityResult.Portable)
        assertTrue(result(access.copy(declared = false)) is SourceSessionPortabilityResult.NeedsAdapter)
    }

    @Test
    fun `refresh policy requires multi device protocol and concurrency evidence not a token name guess`() {
        val refresh = cookie().copy(
            kind = SourceSessionMaterialKind.REFRESH_TOKEN,
            declared = true,
            accountValidated = true,
            expiryValidated = true,
        )
        assertTrue(result(refresh) is SourceSessionPortabilityResult.NeedsAdapter)
        assertTrue(
            result(
                refresh.copy(refreshSemantics = SourceSessionRefreshSemantics.ROTATING),
            ) is SourceSessionPortabilityResult.LocalOnly,
        )
        assertTrue(
            result(
                cookie().copy(refreshSemantics = SourceSessionRefreshSemantics.ROTATING),
            ) is SourceSessionPortabilityResult.LocalOnly,
        )
        val multi = refresh.copy(refreshSemantics = SourceSessionRefreshSemantics.NON_ROTATING_MULTI_DEVICE)
        assertTrue(result(multi) is SourceSessionPortabilityResult.NeedsAdapter)
        assertTrue(
            result(
                multi,
                SourceSessionPortabilityDeclaration(
                    multiDeviceRefreshEvidence = true,
                    concurrencyEvidence = true,
                ),
            ) is SourceSessionPortabilityResult.Portable,
        )
        assertTrue(result(cookie().copy(key = "refresh_token")) is SourceSessionPortabilityResult.Portable)
    }

    @Test
    fun `credentials and undeclared preferences are never exported and groups cannot silently split`() {
        listOf(
            SourceSessionMaterialKind.DEVICE_KEY,
            SourceSessionMaterialKind.USERNAME_PASSWORD,
            SourceSessionMaterialKind.SYNC_CREDENTIAL,
            SourceSessionMaterialKind.PLATFORM_OAUTH,
            SourceSessionMaterialKind.UNDECLARED_PREFERENCES,
        ).forEach {
            assertTrue(result(cookie().copy(kind = it)) is SourceSessionPortabilityResult.LocalOnly)
        }
        val mixed = listOf(cookie(), cookie("bound").copy(knownDeviceBound = true))
        assertTrue(SourceSessionPortability.evaluate(scope(), mixed) is SourceSessionPortabilityResult.LocalOnly)
        val separated = SourceSessionPortability.evaluate(
            scope(),
            mixed,
            SourceSessionPortabilityDeclaration(allowSeparatedGroup = true),
        )
        assertEquals(setOf("cookie"), (separated as SourceSessionPortabilityResult.Portable).ids)
    }

    @Test
    fun `empty duplicate and malformed metadata cannot be called portable`() {
        assertTrue(SourceSessionPortability.evaluate(scope(), emptyList()) !is SourceSessionPortabilityResult.Portable)
        assertTrue(
            SourceSessionPortability.evaluate(
                scope(),
                listOf(cookie(), cookie()),
            ) is SourceSessionPortabilityResult.NeedsAdapter,
        )
    }

    @Test
    fun `account metadata and result string representations redact identifiers`() {
        val canary = "secret-account-canary"
        listOf(
            scope(account = SourceSessionAccountIdentity.Known(canary)),
            SourceSessionAccountIdentity.Known(canary),
            cookie(canary),
            SourceSessionPolicyStamp(canary),
            SourceSessionPortabilityResult.Portable(setOf(canary)),
            SourceSessionPortabilityDeclaration(declaredStorage = mapOf(origin to setOf(canary))),
        ).forEach {
            assertFalse(it.toString().contains(canary))
        }
    }
}

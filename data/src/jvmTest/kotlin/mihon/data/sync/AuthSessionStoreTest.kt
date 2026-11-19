package mihon.data.sync

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.session.AuthApplyReceipt
import mihon.data.sync.session.AuthInboxStatus
import mihon.data.sync.session.AuthOutboxStatus
import mihon.data.sync.session.AuthSessionStore
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.session.AuthExpiryPolicy
import mihon.domain.sync.session.AuthIngestOutcome
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.session.SourceSessionAccountIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.data.Database
import tachiyomi.data.DatabaseMigration
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.JvmDatabaseHandler
import tachiyomi.data.Mangas
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import java.nio.file.Files

class AuthSessionStoreTest {

    @Test
    fun `pending consumer reads only the declared scope after restart`() = runBlocking {
        val file = Files.createTempFile("declared-scope-inbox", ".db")
        val material = passwordMaterial()
        val engine = SyncAeadEngineFactory.create()
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        fun record(scopeKey: String, id: String) = AuthSessionRecord(
            recordId = id, opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, scopeKey),
            scopeId = scopeKey, adapterId = "cookie.declared.v2", adapterVersion = 2,
            accountIdentity = SourceSessionAccountIdentity.Unknown, loginEpoch = "epoch-$id", actorId = "peer",
            seq = 1, parentRefs = emptyList(), kind = AuthRecordKind.SESSION, recordedAtMillis = 1_700_000_000_000L,
            materials = listOf(cookie()),
        )
        val legacy = record("source:42:secret-manga.example.test", "legacy")
        val current = record("declared-cookie-v2:current", "current")
        try {
            val (driver, handler) = openDb(file.toString())
            driver.use {
                val store = AuthSessionStore(handler, engine)
                for (item in listOf(legacy, current)) {
                    store.ingestInbox(
                        material,
                        AuthSessionCryptoCodec.encodeWireEnvelope(
                            AuthSessionCryptoCodec.encrypt(engine, material, item),
                        ),
                    )
                }
            }
            val (reopened, handler2) = openDb(file.toString())
            reopened.use {
                val store = AuthSessionStore(handler2, engine)
                assertEquals(
                    listOf("current"),
                    store.pendingPersistentInbox(
                        material.descriptor.spaceId,
                        material.descriptor.generation,
                        current.opaqueScopeId,
                    ).map { it.recordId },
                )
                assertEquals(
                    2,
                    store.pendingPersistentInbox(material.descriptor.spaceId, material.descriptor.generation).size,
                )
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun openDb(path: String): Pair<JdbcSqliteDriver, JvmDatabaseHandler> {
        val driver = JdbcSqliteDriver("jdbc:sqlite:$path")
        val existingVersion = queryLong(driver, "PRAGMA user_version")
        if (existingVersion == 0L) {
            Database.Schema.create(driver)
            driver.execute(null, "PRAGMA user_version = ${Database.Schema.version}", 0)
        } else if (existingVersion < Database.Schema.version) {
            DatabaseMigration.migrateAtomically(driver, existingVersion, Database.Schema.version)
        }
        val db = Database(
            driver,
            History.Adapter(DateColumnAdapter),
            Mangas.Adapter(StringListColumnAdapter, UpdateStrategyColumnAdapter),
        )
        return driver to JvmDatabaseHandler(db, driver)
    }

    private fun passwordMaterial(spaceId: String = "space-rs04a", generation: Long = 1L): SyncSpaceMaterial =
        SyncSpaceCrypto.create(spaceId, generation, "strong-passphrase-rs04a")

    private fun cookie(value: String = "secret-cookie-needle-123"): AuthMaterialItem = AuthMaterialItem(
        kind = AuthMaterialKind.PERSISTENT_COOKIE,
        name = "session_id",
        value = value,
        domain = "secret-manga.example.test",
        hostOnly = true,
        path = "/",
        expiresAtMillis = 1_900_000_000_000L,
        secure = true,
        httpOnly = true,
        sameSite = "LAX",
    )

    @Test
    fun `schema 47 migrates atomically to 48 and preserves existing data`() {
        val file = Files.createTempFile("auth-v1-migration", ".db")
        try {
            JdbcSqliteDriver("jdbc:sqlite:$file").use { driver ->
                Database.Schema.create(driver)
                // Simulate schema 47 database without sync_auth_* tables.
                driver.execute(null, "DROP TABLE sync_auth_inbox", 0)
                driver.execute(null, "DROP TABLE sync_auth_outbox", 0)
                driver.execute(null, "DROP TABLE sync_auth_scopes", 0)
                driver.execute(
                    null,
                    "INSERT INTO sync_spaces(space_id,generation,repository_owner," +
                        "repository_name,repository_branch,active) " +
                        "VALUES('existing-space',1,'owner','repo','main',1)",
                    0,
                )
                driver.execute(null, "PRAGMA user_version = 47", 0)

                DatabaseMigration.migrateAtomically(driver, 47L, Database.Schema.version)
                assertEquals(Database.Schema.version, queryLong(driver, "PRAGMA user_version"))
                assertEquals(
                    3L,
                    queryLong(
                        driver,
                        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN " +
                            "('sync_auth_scopes','sync_auth_outbox','sync_auth_inbox')",
                    ),
                )
                assertEquals(
                    1L,
                    queryLong(driver, "SELECT COUNT(*) FROM sync_spaces WHERE space_id='existing-space'"),
                )
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `encrypted outbox inbox receipts and watermarks survive restart with zero plaintext in SQLite`() = runBlocking {
        val file = Files.createTempFile("auth-v1-restart", ".db")
        val material = passwordMaterial()
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, "source:42:secret-manga.example.test")
        val aead = SyncAeadEngineFactory.create()

        try {
            val outboxRecord = AuthSessionRecord(
                recordId = "out-1",
                opaqueScopeId = opaque,
                scopeId = "source:42:secret-manga.example.test",
                adapterId = "cookie-host-only",
                adapterVersion = 1,
                accountIdentity = SourceSessionAccountIdentity.Known("alice-secret-account"),
                loginEpoch = "epoch-out-1",
                actorId = "actor-win",
                seq = 1L,
                parentRefs = emptyList(),
                kind = AuthRecordKind.SESSION,
                recordedAtMillis = 1_700_000_000_000L,
                materials = listOf(cookie("secret-cookie-needle-outbox")),
            )
            val remoteRecord = AuthSessionRecord(
                recordId = "in-1",
                opaqueScopeId = opaque,
                scopeId = "source:42:secret-manga.example.test",
                adapterId = "cookie-host-only",
                adapterVersion = 1,
                accountIdentity = SourceSessionAccountIdentity.Known("alice-secret-account"),
                loginEpoch = "epoch-out-1",
                actorId = "actor-android",
                seq = 1L,
                parentRefs = listOf("out-1"),
                kind = AuthRecordKind.SESSION,
                recordedAtMillis = 1_700_000_001_000L,
                materials = listOf(cookie("secret-cookie-needle-inbox")),
            )
            val remoteWire = AuthSessionCryptoCodec.encodeWireEnvelope(
                AuthSessionCryptoCodec.encrypt(aead, material, remoteRecord),
            )

            // Process 1: enqueue outbox, ingest inbox, record apply receipt, then close DB.
            val (driver1, handler1) = openDb(file.toString())
            driver1.use {
                val store = AuthSessionStore(handler1, aead) { 1_700_000_010_000L }
                store.enqueueOutbox(material, outboxRecord)
                val ingested = store.ingestInbox(material, remoteWire)
                assertEquals(AuthIngestOutcome.ACCEPTED_ACTIVE, ingested.outcome)
                assertEquals(AuthInboxStatus.PENDING_APPLY, ingested.inboxStatus)

                val receipt = AuthApplyReceipt(
                    recordId = "in-1",
                    operationId = "op-native-1",
                    outcome = "APPLIED",
                    localOperationGeneration = 7L,
                    appliedAtMillis = 1_700_000_010_000L,
                )
                store.recordApplyOutcome(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                    opaque,
                    "in-1",
                    AuthInboxStatus.APPLIED,
                    receipt,
                )
            }

            // Raw SQLite inspection: zero plaintext secret values, domains, or account names.
            val rawBytes = Files.readAllBytes(file)
            val rawAscii = rawBytes.toString(Charsets.ISO_8859_1)
            assertFalse("secret-cookie-needle-outbox" in rawAscii)
            assertFalse("secret-cookie-needle-inbox" in rawAscii)
            assertFalse("secret-manga.example.test" in rawAscii)
            assertFalse("alice-secret-account" in rawAscii)

            // Process 2: reopen same SQLite file and verify full durable recovery.
            val (driver2, handler2) = openDb(file.toString())
            driver2.use {
                val store = AuthSessionStore(handler2, aead) { 1_700_000_020_000L }
                val queued = store.queuedOutbox(material.descriptor.spaceId, material.descriptor.generation)
                assertEquals(1, queued.size)
                assertEquals("out-1", queued.single().recordId)

                val scope = store.scope(material.descriptor.spaceId, material.descriptor.generation, opaque)
                assertNotNull(scope)
                assertEquals("in-1", scope!!.appliedHeadId)
                assertEquals("op-native-1", scope.appliedReceipt?.operationId)
                assertEquals(1L, scope.causalState.actorWatermarks["actor-win"])
                assertEquals(1L, scope.causalState.actorWatermarks["actor-android"])

                val inboxEntries = store.inboxForScope(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                    opaque,
                )
                assertEquals(1, inboxEntries.size)
                val decrypted = store.decryptInboxEntry(material, inboxEntries.single())
                assertEquals(remoteRecord, decrypted)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `transaction rollback leaves no partial state and none or wrong key is rejected`() = runBlocking {
        val file = Files.createTempFile("auth-v1-tx", ".db")
        val material = passwordMaterial()
        val wrongKey = passwordMaterial()
        val none = SyncSpaceCrypto.create("space-none", 1L, "")
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, "scope-tx")
        val aead = SyncAeadEngineFactory.create()

        try {
            val (driver, handler) = openDb(file.toString())
            driver.use {
                val store = AuthSessionStore(handler, aead) { 1_700_000_000_000L }
                val rec = AuthSessionRecord(
                    recordId = "rec-tx-1",
                    opaqueScopeId = opaque,
                    scopeId = "scope-tx",
                    adapterId = "cookie-host-only",
                    adapterVersion = 1,
                    accountIdentity = SourceSessionAccountIdentity.Unknown,
                    loginEpoch = "epoch-tx",
                    actorId = "actor-a",
                    seq = 1L,
                    parentRefs = emptyList(),
                    kind = AuthRecordKind.SESSION,
                    materials = listOf(cookie()),
                )

                // None space produces zero DB rows.
                assertThrows(SyncCryptoException::class.java) {
                    runBlocking { store.enqueueOutbox(none, rec) }
                }
                assertTrue(store.scopesForSpace("space-none", 1L).isEmpty())

                // Mid-transaction failure rolls back both scope and outbox atomically.
                assertThrows(IllegalStateException::class.java) {
                    runBlocking {
                        store.enqueueOutbox(material, rec) {
                            throw IllegalStateException("simulated crash mid-tx")
                        }
                    }
                }
                assertNull(store.scope(material.descriptor.spaceId, material.descriptor.generation, opaque))
                assertTrue(store.queuedOutbox(material.descriptor.spaceId, material.descriptor.generation).isEmpty())

                // Wrong key inbox ingest leaves zero DB rows.
                val wire = AuthSessionCryptoCodec.encodeWireEnvelope(
                    AuthSessionCryptoCodec.encrypt(aead, material, rec),
                )
                assertThrows(SyncCryptoException::class.java) {
                    runBlocking { store.ingestInbox(wrongKey, wire) }
                }
                assertTrue(
                    store.inboxForScope(wrongKey.descriptor.spaceId, wrongKey.descriptor.generation, opaque).isEmpty(),
                )
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `ephemeral session rules and compaction preserving revocation tombstones`() = runBlocking {
        val file = Files.createTempFile("auth-v1-ephemeral", ".db")
        val material = passwordMaterial()
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, "scope-eph")
        val aead = SyncAeadEngineFactory.create()

        try {
            val (driver, handler) = openDb(file.toString())
            driver.use {
                val now = 1_700_000_000_000L
                val store = AuthSessionStore(handler, aead) { now }

                // Ephemeral outbox record discarded on restart with different processSessionId.
                val ephOut = AuthSessionRecord(
                    recordId = "eph-out-1",
                    opaqueScopeId = opaque,
                    scopeId = "scope-eph",
                    adapterId = "session-adapter",
                    adapterVersion = 1,
                    accountIdentity = SourceSessionAccountIdentity.Unknown,
                    loginEpoch = "epoch-eph-1",
                    actorId = "actor-a",
                    seq = 1L,
                    parentRefs = emptyList(),
                    kind = AuthRecordKind.SESSION,
                    expiryPolicy = AuthExpiryPolicy.EphemeralSession("proc-old", now, now + 60_000L),
                    materials = listOf(cookie().copy(kind = AuthMaterialKind.SESSION_COOKIE, expiresAtMillis = null)),
                )
                store.enqueueOutbox(material, ephOut)
                assertEquals(1, store.queuedOutbox(material.descriptor.spaceId, material.descriptor.generation).size)
                store.discardStaleEphemeralOutbox(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                    "proc-new",
                )
                assertTrue(store.queuedOutbox(material.descriptor.spaceId, material.descriptor.generation).isEmpty())

                // Ephemeral inbox record is NOT returned by pendingPersistentInbox.
                val ephIn = ephOut.copy(recordId = "eph-in-1", actorId = "actor-b", parentRefs = listOf("eph-out-1"))
                val ephWire = AuthSessionCryptoCodec.encodeWireEnvelope(
                    AuthSessionCryptoCodec.encrypt(aead, material, ephIn),
                )
                val ephIngest = store.ingestInbox(material, ephWire)
                assertEquals(AuthIngestOutcome.ACCEPTED_ACTIVE, ephIngest.outcome)
                assertTrue(
                    store.pendingPersistentInbox(material.descriptor.spaceId, material.descriptor.generation).isEmpty(),
                )

                // Revoke epoch-rev-1, compact scope, then replay old offline ciphertext -> still rejected!
                val revoke = AuthSessionRecord(
                    recordId = "rev-compact-1",
                    opaqueScopeId = opaque,
                    scopeId = "scope-eph",
                    adapterId = "cookie-host-only",
                    adapterVersion = 1,
                    accountIdentity = SourceSessionAccountIdentity.Unknown,
                    loginEpoch = "",
                    actorId = "actor-a",
                    seq = 2L,
                    parentRefs = listOf("eph-in-1"),
                    kind = AuthRecordKind.REVOKE,
                    revokedEpochs = setOf("epoch-rev-1"),
                    revocationWatermark = 2L,
                )
                val revokeWire = AuthSessionCryptoCodec.encodeWireEnvelope(
                    AuthSessionCryptoCodec.encrypt(aead, material, revoke),
                )
                assertEquals(AuthIngestOutcome.ACCEPTED_REVOKED, store.ingestInbox(material, revokeWire).outcome)
                store.recordApplyOutcome(
                    material.descriptor.spaceId,
                    material.descriptor.generation,
                    opaque,
                    "rev-compact-1",
                    AuthInboxStatus.APPLIED,
                )
                val compacted = store.compactScope(material.descriptor.spaceId, material.descriptor.generation, opaque)
                assertNotNull(compacted)
                assertTrue("epoch-rev-1" in compacted!!.causalState.revokedEpochs)

                val replayOld = AuthSessionRecord(
                    recordId = "old-replay-after-compact",
                    opaqueScopeId = opaque,
                    scopeId = "scope-eph",
                    adapterId = "cookie-host-only",
                    adapterVersion = 1,
                    accountIdentity = SourceSessionAccountIdentity.Unknown,
                    loginEpoch = "epoch-rev-1",
                    actorId = "actor-offline",
                    seq = 1L,
                    parentRefs = emptyList(),
                    kind = AuthRecordKind.SESSION,
                    materials = listOf(cookie()),
                )
                val replayWire = AuthSessionCryptoCodec.encodeWireEnvelope(
                    AuthSessionCryptoCodec.encrypt(aead, material, replayOld),
                )
                assertEquals(AuthIngestOutcome.REJECTED_REVOKED_EPOCH, store.ingestInbox(material, replayWire).outcome)

                // Space purge removes all auth records for that generation.
                store.purgeSpace(material.descriptor.spaceId, material.descriptor.generation)
                assertTrue(store.scopesForSpace(material.descriptor.spaceId, material.descriptor.generation).isEmpty())
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun queryLong(driver: JdbcSqliteDriver, sql: String): Long = driver.executeQuery(
        null,
        sql,
        { cursor ->
            cursor.next()
            app.cash.sqldelight.db.QueryResult.Value(cursor.getLong(0)!!)
        },
        0,
    ).value
}

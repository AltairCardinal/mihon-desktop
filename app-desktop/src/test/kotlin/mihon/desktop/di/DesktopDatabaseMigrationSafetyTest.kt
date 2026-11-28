package mihon.desktop.di

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.data.Database
import tachiyomi.data.LegacySyncSchema32Contract
import tachiyomi.domain.creator.model.CreatorArchivePhysicalSchema
import java.io.File

class DesktopDatabaseMigrationSafetyTest {
    @TempDir lateinit var directory: File

    @Test
    fun `database open failure preserves the original file and reports its path`() {
        val database = File(directory, "mihon.db").apply { writeText("not sqlite") }
        val original = database.readBytes()

        val failure = shouldThrow<IllegalStateException> { createDriver(database) }

        database.readBytes().contentEquals(original) shouldBe true
        failure.message.orEmpty() shouldContain database.absolutePath
        failure.message.orEmpty() shouldContain "preserved"
    }

    @Test
    fun `fresh database enables and enforces foreign keys before returning`() {
        val database = File(directory, "mihon.db")

        createDriver(database).use { driver ->
            assertForeignKeysEnforced(driver)
        }
    }

    @Test
    fun `a failed schema creation rolls back the tables it already created`() {
        val database = File(directory, "mihon.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}")

        shouldThrow<IllegalStateException> {
            createSchemaAtomically(driver) { created ->
                created.execute(null, "CREATE TABLE probe(id INTEGER)", 0)
                error("the schema creation failed")
            }
        }

        // The creation runs as one transaction, so the table is gone with it.
        driver.executeQuery(
            identifier = null,
            sql = "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'probe')",
            parameters = 0,
            mapper = { cursor ->
                app.cash.sqldelight.db.QueryResult.Value(cursor.next().value && cursor.getLong(0) == 1L)
            },
            binders = null,
        ).value shouldBe false
        driver.close()
    }

    @Test
    fun `a failed schema creation leaves no database behind`() {
        val database = File(directory, "mihon.db")

        shouldThrow<IllegalStateException> {
            createDriver(database) { driver ->
                driver.execute(null, "CREATE TABLE probe(id INTEGER)", 0)
                error("the schema creation failed")
            }
        }

        // A database with only half of its schema must not survive: the next start
        // would take it for an existing database and migrate it.
        database.exists() shouldBe false
    }

    @Test
    fun `existing current database re-enables foreign keys on every connection`() {
        val database = File(directory, "mihon.db")
        createDriver(database).close()

        createDriver(database).use { driver ->
            queryUserVersion(driver) shouldBe Database.Schema.version.toInt()
            assertForeignKeysEnforced(driver)
        }
    }

    @Test
    fun `version 49 startup recreates the missing favorite date table without resuming a user pause`() {
        val database = File(directory, "mihon.db")
        createDriver(database).use { driver ->
            listOf("sync_auth_scopes", "sync_auth_outbox", "sync_auth_inbox").forEach { table ->
                driver.execute(null, "DROP TABLE $table", 0)
            }
            driver.execute(null, "DROP TABLE sync_favorite_date_imports", 0)
            driver.execute(null, "PRAGMA user_version = 49", 0)
            driver.execute(
                null,
                "INSERT INTO sync_spaces VALUES ('space', 1, 'owner', 'repo', 'main', 1, 1)",
                0,
            )
            driver.execute(
                null,
                """
                INSERT INTO sync_runtime_runs
                    (run_id, space_id, generation, trigger, state, phase, stop_reason, attempt_id,
                     created_at, updated_at, last_progress_at)
                VALUES
                    ('blocked', 'space', 1, 'PERIODIC', 'BLOCKED', 'CHECKING', 'UNKNOWN', 1, 1, 1, 1),
                    ('paused', 'space', 1, 'MANUAL', 'PAUSED_USER', 'CHECKING', 'user', 1, 2, 2, 2)
                """.trimIndent(),
                0,
            )
        }

        repeat(2) {
            createDriver(database).use { driver ->
                queryUserVersion(driver) shouldBe Database.Schema.version.toInt()
                queryLong(driver, "SELECT COUNT(*) FROM sync_favorite_date_imports") shouldBe 0L
                queryString(driver, "SELECT state FROM sync_runtime_runs WHERE run_id = 'paused'") shouldBe "PAUSED_USER"
                queryString(driver, "SELECT state FROM sync_runtime_runs WHERE run_id = 'blocked'") shouldBe "BLOCKED"
                assertForeignKeysEnforced(driver)
            }
        }
    }

    @Test
    fun `source session preview databases gain main schema without replacing the encrypted inbox`() {
        for (oldVersion in listOf(48, 49)) {
            val database = File(directory, "preview-$oldVersion.db")
            createDriver(database).use { driver ->
                driver.execute(null, "DROP TABLE sync_favorite_date_imports", 0)
                driver.execute(null, "DROP TABLE sync_upload_groups", 0)
                driver.execute(
                    null,
                    """
                    INSERT INTO sync_auth_inbox
                        (space_id, generation, opaque_scope_id, record_id, record_kind, actor_id, seq,
                         login_epoch, ciphertext_blob, plaintext_sha256, received_at, local_guard_hmac)
                    VALUES ('preview', 1, 'sc', 'record', 'SESSION', 'peer', 1,
                            'epoch', X'ABCD', 'digest', 1, 'persisted-guard')
                    """.trimIndent(),
                    0,
                )
                if (oldVersion == 48) {
                    driver.execute(null, "ALTER TABLE sync_auth_inbox DROP COLUMN local_guard_hmac", 0)
                }
                driver.execute(
                    null,
                    "INSERT INTO sync_spaces VALUES ('site', 1, 'owner', 'repo', 'main', 1, 1)",
                    0,
                )
                driver.execute(
                    null,
                    """
                    INSERT INTO sync_runtime_runs
                        (run_id, space_id, generation, trigger, state, phase, stop_reason, attempt_id,
                         created_at, updated_at, last_progress_at)
                    VALUES ('blocked', 'site', 1, 'PERIODIC', 'BLOCKED', 'CHECKING', 'UNKNOWN', 1, 1, 1, 1)
                    """.trimIndent(),
                    0,
                )
                driver.execute(null, "PRAGMA user_version = $oldVersion", 0)
            }
            repeat(2) {
                createDriver(database).use { driver ->
                    queryUserVersion(driver) shouldBe Database.Schema.version.toInt()
                    queryLong(driver, "SELECT COUNT(*) FROM sync_favorite_date_imports") shouldBe 0L
                    queryLong(driver, "SELECT COUNT(*) FROM sync_upload_groups") shouldBe 0L
                    queryString(driver, "SELECT hex(ciphertext_blob) FROM sync_auth_inbox") shouldBe "ABCD"
                    queryString(driver, "SELECT state FROM sync_runtime_runs") shouldBe "BLOCKED"
                    queryString(driver, "SELECT local_guard_hmac FROM sync_auth_inbox") shouldBe
                        if (oldVersion == 49) "persisted-guard" else null
                    assertForeignKeysEnforced(driver)
                }
            }
        }
    }

    @Test
    fun `main version 50 starts source sessions while preserving existing sync rows`() {
        val database = File(directory, "main-50.db")
        createDriver(database).use { driver ->
            listOf("sync_auth_scopes", "sync_auth_outbox", "sync_auth_inbox").forEach { table ->
                driver.execute(null, "DROP TABLE $table", 0)
            }
            driver.execute(null, "PRAGMA user_version = 50", 0)
            driver.execute(null, "INSERT INTO sync_spaces VALUES ('main', 1, 'owner', 'repo', 'main', 1, 1)", 0)
            driver.execute(null, "INSERT INTO sync_favorite_date_imports VALUES ('main', 1)", 0)
        }
        createDriver(database).use { driver ->
            queryUserVersion(driver) shouldBe Database.Schema.version.toInt()
            queryString(driver, "SELECT space_id FROM sync_favorite_date_imports") shouldBe "main"
            queryLong(driver, "SELECT COUNT(*) FROM sync_auth_inbox WHERE local_guard_hmac IS NOT NULL") shouldBe 0L
        }
    }

    @Test
    fun `incomplete preview schema rolls back without filling source session tables`() {
        val database = File(directory, "preview-incomplete.db")
        createDriver(database).use { driver ->
            driver.execute(null, "DROP TABLE sync_auth_outbox", 0)
            driver.execute(null, "DROP TABLE sync_upload_groups", 0)
            driver.execute(null, "PRAGMA user_version = 49", 0)
        }
        shouldThrow<IllegalStateException> { createDriver(database) }
        JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}").use { driver ->
            queryUserVersion(driver) shouldBe 49
            queryLong(driver, "SELECT COUNT(*) FROM sqlite_master WHERE name = 'sync_auth_outbox'") shouldBe 0L
            queryLong(driver, "SELECT COUNT(*) FROM sqlite_master WHERE name = 'sync_upload_groups'") shouldBe 0L
        }
    }

    @Test
    fun `synthetic version 32 without runtime tables opens and preserves existing sync data`() {
        val database = File(directory, "mihon.db")
        JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}").use { driver ->
            LegacySyncSchema32Contract.prepareWithoutRuntime(driver)
        }

        createDriver(database).use { driver ->
            LegacySyncSchema32Contract.assertMigrated(driver, hadRuntime = false)
            assertForeignKeysEnforced(driver)
        }
    }

    @Test
    fun `synthetic version 32 with runtime history keeps it while upgrading`() {
        val database = File(directory, "mihon.db")
        JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}").use {
            LegacySyncSchema32Contract.prepareWithRuntime(it)
        }

        createDriver(database).use { driver ->
            LegacySyncSchema32Contract.assertMigrated(driver, hadRuntime = true)
            assertForeignKeysEnforced(driver)
        }
    }

    @Test
    fun `synthetic version 32 runtime repair rolls back when a later migration fails`() {
        val database = File(directory, "mihon.db")
        JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}").use { driver ->
            LegacySyncSchema32Contract.prepareWithoutRuntime(driver)
            driver.execute(null, "CREATE TABLE sync_snapshot_manifest_entries(unexpected TEXT)", 0)
        }

        shouldThrow<IllegalStateException> { createDriver(database) }

        JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}").use {
            LegacySyncSchema32Contract.assertRepairRolledBack(it)
        }
    }

    @Test
    fun `valid synthetic v15 upgrades atomically with the complete archive and effective foreign keys`() {
        val database = File(directory, "mihon.db")
        createSyntheticV15(database, recordedVersion = 15)

        createDriver(database).use { driver ->
            queryUserVersion(driver) shouldBe Database.Schema.version.toInt()
            queryLong(
                driver,
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name LIKE 'author_archive_%'",
            ) shouldBe CreatorArchivePhysicalSchema.tables.size.toLong()
            queryLong(driver, "SELECT COUNT(*) FROM pragma_foreign_key_check") shouldBe 0L
            queryLong(
                driver,
                "SELECT COUNT(*) FROM pragma_table_info('extension_repos') " +
                    "WHERE name IN ('index_url', 'extension_list_url', 'contact_discord')",
            ) shouldBe 3L
            assertForeignKeysEnforced(driver)
        }
    }

    @Test
    fun `failed synthetic v15 migration preserves its version legacy rows and integrity`() {
        val database = File(directory, "mihon.db")
        createSyntheticV15(database, recordedVersion = 15) { driver ->
            driver.execute(null, "INSERT INTO creators VALUES (7, 'Sentinel', 'sentinel', 'Sentinel', '', 1, 1)", 0)
            driver.execute(null, "INSERT INTO manga_creators VALUES (404, 999, 'author', 'orphan', 1.0, 'failure')", 0)
        }

        shouldThrow<IllegalStateException> { createDriver(database) }

        JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}").use { driver ->
            queryUserVersion(driver) shouldBe 15
            queryLong(driver, "SELECT COUNT(*) FROM creators WHERE _id = 7") shouldBe 1L
            queryLong(driver, "SELECT COUNT(*) FROM manga_creators WHERE creator_id = 999") shouldBe 1L
            queryLong(
                driver,
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name LIKE 'author_archive_%'",
            ) shouldBe 0L
            queryString(driver, "PRAGMA integrity_check") shouldBe "ok"
        }
    }

    @Test
    fun `interrupted version 11 marker with complete v15 objects resumes and records latest version`() {
        val database = File(directory, "mihon.db")
        createSyntheticV15(database, recordedVersion = 11)

        createDriver(database).close()

        JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}").use { driver ->
            queryUserVersion(driver) shouldBe Database.Schema.version.toInt()
        }
        createDriver(database).close()
    }

    private fun createSyntheticV15(
        database: File,
        recordedVersion: Int,
        seed: (JdbcSqliteDriver) -> Unit = {},
    ) {
        JdbcSqliteDriver("jdbc:sqlite:${database.absolutePath}").use { driver ->
            Database.Schema.create(driver)
            tachiyomi.data.LegacySyncSchema32Contract.removeChapterDirectoryAdditions(driver)
            val laterSyncTables = driver.executeQuery(
                null,
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name GLOB 'sync_*'",
                { cursor ->
                    app.cash.sqldelight.db.QueryResult.Value(
                        buildList {
                            while (cursor.next().value) add(requireNotNull(cursor.getString(0)))
                        },
                    )
                },
                0,
            ).value
            laterSyncTables.forEach { table ->
                driver.execute(null, "DROP TABLE $table", 0)
            }
            driver.execute(null, "ALTER TABLE mangas DROP COLUMN memo", 0)
            driver.execute(null, "ALTER TABLE chapters DROP COLUMN memo", 0)
            // Restore the pre-v19 repository shape before exercising the actual migrations.
            listOf("index_url", "extension_list_url", "contact_discord").forEach { column ->
                driver.execute(null, "ALTER TABLE extension_repos DROP COLUMN $column", 0)
            }
            CreatorArchivePhysicalSchema.tables.asReversed().forEach { table ->
                driver.execute(null, "DROP TABLE IF EXISTS ${table.name}", 0)
            }
            driver.execute(null, "PRAGMA user_version = $recordedVersion", 0)
            seed(driver)
        }
    }

    private fun assertForeignKeysEnforced(driver: app.cash.sqldelight.db.SqlDriver) {
        queryLong(driver, "PRAGMA foreign_keys") shouldBe 1L
        shouldThrow<Exception> {
            driver.execute(
                null,
                "INSERT INTO author_archive_aliases(creator_id, raw_alias, normalized_alias, source, evidence, " +
                    "confidence, is_manual, created_at, last_modified_at) " +
                    "VALUES (999, 'orphan', 'orphan', 'test', 'test', 1.0, 0, 1, 1)",
                0,
            )
        }
    }

    private fun queryUserVersion(driver: app.cash.sqldelight.db.SqlDriver): Int = driver.executeQuery(
        null,
        "PRAGMA user_version",
        { cursor ->
            app.cash.sqldelight.db.QueryResult.Value(
                if (cursor.next().value) cursor.getLong(0)!!.toInt() else 0,
            )
        },
        0,
    ).value

    private fun queryLong(driver: app.cash.sqldelight.db.SqlDriver, sql: String): Long = driver.executeQuery(
        null,
        sql,
        { cursor -> app.cash.sqldelight.db.QueryResult.Value(if (cursor.next().value) cursor.getLong(0)!! else -1L) },
        0,
    ).value

    private fun queryString(driver: app.cash.sqldelight.db.SqlDriver, sql: String): String? = driver.executeQuery(
        null,
        sql,
        { cursor -> app.cash.sqldelight.db.QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null) },
        0,
    ).value
}

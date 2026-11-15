package eu.kanade.tachiyomi.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf

class CookiePartitionKnowledgeContract {
    fun unknownPartitionCannotBecomeAnImportedUnpartitionedCookie() {
        val base = snapshot(emptyList())
        val web = snapshot(listOf(cookie()))
        assertEquals(CookieRejection.NeedsAdapter, SourceSessionMerge.validateImport(base, web))
        assertEquals(
            CookieMergeResult.Rejected(CookieRejection.NeedsAdapter),
            SourceSessionMerge.reconcile(base, web, base, 1_000),
        )
    }

    fun learningPartitionKnowledgeCannotOverwriteConcurrentHttpChange() {
        val before = cookie()
        val base = snapshot(listOf(before))
        val web = snapshot(listOf(before.copy(partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED)))
        val latest = before.copy(value = "http-latest", partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED)
        val current = snapshot(listOf(latest)).copy(revision = 2)
        val merged =
            assertInstanceOf(
                CookieMergeResult.Merged::class.java,
                SourceSessionMerge.reconcile(base, web, current, 1_000),
            )
        assertEquals(listOf(latest), merged.cookies)
        assertInstanceOf(CookieChange.Unknown::class.java, merged.delta.changes.single())
    }

    fun partitionKeyAndDeclaredKnowledgeMustAgreeEvenWhenPartitioningIsSupported() {
        val wrong = cookie().copy(
            partitionKey = "https://top.example",
            partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
        )
        assertEquals(
            CookieRejection.InvalidCookie,
            SourceSessionMerge.validate(snapshot(listOf(wrong)), CookieCapabilities(partitioned = true)),
        )
    }

    private fun cookie() = SessionCookie(
        "sid",
        "value",
        "example.com",
        true,
        "/",
        null,
        true,
        true,
        SessionCookieSameSite.LAX,
    )
    private fun snapshot(
        cookies: List<SessionCookie>,
    ) = CookieSnapshot(
        CookieScope("knowledge", setOf("example.com")),
        1,
        "epoch",
        1_000,
        cookies,
        CookieCoverage.FullDomains(setOf("example.com")),
    )
}

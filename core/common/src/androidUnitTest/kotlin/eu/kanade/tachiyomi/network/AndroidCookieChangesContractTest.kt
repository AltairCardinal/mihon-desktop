package eu.kanade.tachiyomi.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidCookieChangesContractTest {
    private val registered = mutableListOf<AndroidCookieWatch>()
    private val url = "https://registry.example.test/".toHttpUrl()
    private fun watch(id: String, hosts: Set<String> = setOf(url.host)): AndroidCookieWatch =
        AndroidCookieChanges.watch(CookieScope(id, hosts), CookieKey("auth", url.host, "/"), url)!!
            .also { registered.add(it) }

    private fun unavailableJar(): AndroidCookieJar {
        val prior = eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible
        return try {
            eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible = false
            AndroidCookieJar()
        } finally {
            eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible = prior
        }
    }

    @After fun close() {
        registered.forEach(AndroidCookieChanges::close)
    }

    @Test fun inputIsFrozenAndClosedIdentityNeverRevives() {
        val hosts = mutableSetOf(url.host)
        val first = watch("frozen", hosts)
        val old = AndroidCookieChanges.begin(first)
        hosts.clear()
        assertEquals(setOf(url.host), first.scope.allowedHosts)
        AndroidCookieChanges.close(first)
        val next = watch("frozen")
        assertTrue(first.identity != next.identity)
        assertEquals(
            AndroidCookieObservation.Stale,
            AndroidCookieChanges.collect(next, old, unavailableJar()),
        )
    }

    @Test fun registrationsAreBoundedAndMalformedDeclarationsAreRejected() {
        assertNull(
            AndroidCookieChanges.watch(
                CookieScope("", setOf(url.host)),
                CookieKey("auth", url.host, "/"),
                url,
            ),
        )
        assertNull(
            AndroidCookieChanges.watch(
                CookieScope("x".repeat(257), setOf(url.host)),
                CookieKey("auth", url.host, "/"),
                url,
            ),
        )
        assertNull(
            AndroidCookieChanges.watch(
                CookieScope("large-key", setOf(url.host)),
                CookieKey("x".repeat(1025), url.host, "/"),
                url,
            ),
        )
        repeat(64) { watch("bounded-$it") }
        assertNull(
            AndroidCookieChanges.watch(
                CookieScope("overflow", setOf(url.host)),
                CookieKey("auth", url.host, "/"),
                url,
            ),
        )
        AndroidCookieChanges.close(registered.first())
        assertNotNull(watch("replacement"))
        assertNull(
            AndroidCookieChanges.watch(
                CookieScope("invalid", setOf(url.host)),
                CookieKey("bad name", url.host, "/"),
                url,
            ),
        )
    }

    @Test fun eventOverflowAndInvalidCursorsRequireRescan() {
        val watch = watch("events")
        repeat(65) {
            val op = AndroidCookieChanges.start(url.host, AndroidCookieChangeOrigin.JarWrite)
            AndroidCookieChanges.complete(op)
        }
        val events = AndroidCookieChanges.events(watch)
        assertEquals(64, events.events.size)
        assertTrue(events.rescanRequired)
        assertTrue(AndroidCookieChanges.events(watch, -1).rescanRequired)
        assertTrue(AndroidCookieChanges.events(watch, Long.MAX_VALUE).rescanRequired)
        assertFalse(AndroidCookieChanges.events(watch, events.events.last().sequence).rescanRequired)
    }

    @Test fun alreadyVerifiedDeleteFactIsNotLostWhenCompletionIsDeliveredAfterANewerWrite() {
        val watch = watch("late-delete-fact")
        val clear = AndroidCookieChanges.start(url.host, AndroidCookieChangeOrigin.HostClear)
        val verifiedBeforeNewWrite = setOf(watch.identity)
        val write = AndroidCookieChanges.start(url.host, AndroidCookieChangeOrigin.JarWrite)
        AndroidCookieChanges.complete(write)
        AndroidCookieChanges.complete(clear, verifiedBeforeNewWrite)
        assertTrue(AndroidCookieChanges.events(watch).events.single { it.operation == clear.id }.explicitDelete)
    }

    @Test fun verifiedDeleteSurvivesALaterSaveAndRemoteApplyDoesNotFeedBack() {
        val watch = watch("delete")
        val clear = AndroidCookieChanges.start(url.host, AndroidCookieChangeOrigin.HostClear)
        AndroidCookieChanges.complete(clear, setOf(watch.identity))
        val write = AndroidCookieChanges.start(url.host, AndroidCookieChangeOrigin.JarWrite)
        AndroidCookieChanges.complete(write)
        val events = AndroidCookieChanges.events(watch).events
        assertEquals(listOf(true, false), events.map { it.explicitDelete })
        assertEquals(listOf(clear.id, write.id), events.map { it.operation })
        val old = AndroidCookieChanges.begin(watch)
        AndroidCookieChanges.authorityBoundary()
        assertEquals(events, AndroidCookieChanges.events(watch).events)
        assertEquals(
            AndroidCookieObservation.Stale,
            AndroidCookieChanges.collect(watch, old, unavailableJar()),
        )
    }

    @Test fun historicDeleteIsNotCurrentAfterAnotherHostMutation() {
        val watch = watch("logout-current-operation")
        val deletion = AndroidCookieChanges.start(url.host, AndroidCookieChangeOrigin.JarWrite)
        AndroidCookieChanges.complete(deletion, setOf(watch.identity))
        val generation = requireNotNull(AndroidCookieChanges.hostOperationGeneration(url.host))
        assertTrue(AndroidCookieChanges.isCurrentOperation(url.host, deletion.id, generation))
        val replacement = AndroidCookieChanges.start(url.host, AndroidCookieChangeOrigin.JarWrite)
        AndroidCookieChanges.complete(replacement)
        assertFalse(AndroidCookieChanges.isCurrentOperation(url.host, deletion.id, generation))
    }

    @Test fun disjointHostClearIsNotSupersededByUnrelatedHostWrite() {
        val urlA = "https://site-a.example.test/".toHttpUrl()
        val urlB = "https://site-b.other.test/".toHttpUrl()
        val watchA = AndroidCookieChanges.watch(
            CookieScope("disjoint-a", setOf(urlA.host)),
            CookieKey("auth", urlA.host, "/"),
            urlA,
        )!!.also { registered.add(it) }
        val watchB = AndroidCookieChanges.watch(
            CookieScope("disjoint-b", setOf(urlB.host)),
            CookieKey("auth", urlB.host, "/"),
            urlB,
        )!!.also { registered.add(it) }

        val clearA = AndroidCookieChanges.start(urlA.host, AndroidCookieChangeOrigin.HostClear)
        val writeB = AndroidCookieChanges.start(urlB.host, AndroidCookieChangeOrigin.JarWrite, limited = true)
        AndroidCookieChanges.complete(writeB)

        assertTrue(
            "Unrelated host write should not supersede site-a clear",
            AndroidCookieChanges.current(clearA),
        )
        AndroidCookieChanges.complete(clearA, setOf(watchA.identity))
        assertTrue(AndroidCookieChanges.events(watchA).events.single { it.operation == clearA.id }.explicitDelete)
        assertTrue(AndroidCookieChanges.events(watchB).events.none { it.explicitDelete })
    }

    @Test fun intersectingSameHostAndGlobalOperationsSupersedePendingClear() {
        val urlA = "https://same-a.example.test/".toHttpUrl()
        val clearSame = AndroidCookieChanges.start(urlA.host, AndroidCookieChangeOrigin.HostClear)
        val writeSame = AndroidCookieChanges.start(urlA.host, AndroidCookieChangeOrigin.JarWrite)
        assertFalse(AndroidCookieChanges.current(clearSame))
        AndroidCookieChanges.complete(writeSame)
        AndroidCookieChanges.complete(clearSame)

        val clearGlobal = AndroidCookieChanges.start(urlA.host, AndroidCookieChangeOrigin.HostClear)
        val globalClear = AndroidCookieChanges.start(null, AndroidCookieChangeOrigin.HostClear)
        assertFalse(AndroidCookieChanges.current(clearGlobal))
        AndroidCookieChanges.complete(globalClear)
        AndroidCookieChanges.complete(clearGlobal)

        val clearAuthority = AndroidCookieChanges.start(urlA.host, AndroidCookieChangeOrigin.HostClear)
        AndroidCookieChanges.authorityBoundary()
        assertFalse(AndroidCookieChanges.current(clearAuthority))
        AndroidCookieChanges.complete(clearAuthority)

        val subA = "https://a.shared.example.test/".toHttpUrl()
        val subB = "https://b.shared.example.test/".toHttpUrl()
        val domainCookie = okhttp3.Cookie.Builder()
            .name("sid")
            .value("1")
            .domain("shared.example.test")
            .path("/")
            .build()
        val clearSubA = AndroidCookieChanges.start(subA.host, AndroidCookieChangeOrigin.HostClear)
        val domainWriteFromB = AndroidCookieChanges.start(
            target = AndroidCookieScopeTarget.forCookies(subB.host, listOf(domainCookie)),
            origin = AndroidCookieChangeOrigin.JarWrite,
            limited = true,
            host = subB.host,
        )
        assertFalse(
            "Domain cookie covering parent domain must supersede sibling subdomain clear",
            AndroidCookieChanges.current(clearSubA),
        )
        AndroidCookieChanges.complete(domainWriteFromB)
        AndroidCookieChanges.complete(clearSubA)
    }

    @Test fun revisitingRecordedSixteenthNavigationHostKeepsObservationActive() {
        val watch = watch("nav-capacity")
        val firstHost = "https://nav-1.example.test/".toHttpUrl()
        val visit = AndroidCookieChanges.openWebView(firstHost)
        for (index in 2..16) {
            AndroidCookieChanges.webViewNavigation(visit, "https://nav-$index.example.test/".toHttpUrl())
        }
        val beforeRevisit = AndroidCookieChanges.events(watch).events.last().operation
        AndroidCookieChanges.webViewNavigation(visit, "https://nav-16.example.test/other".toHttpUrl())
        val afterRevisit = AndroidCookieChanges.events(watch).events.last().operation
        AndroidCookieChanges.returnFromWebView(visit)
        val latestSequence = AndroidCookieChanges.events(watch).events.last().sequence

        assertTrue("Revisiting 16th host must still advance navigation operation", afterRevisit > beforeRevisit)
        assertFalse(
            "Revisiting an already-recorded 16th host must not mark observation unsupported",
            AndroidCookieChanges.events(watch, latestSequence).rescanRequired,
        )
    }
}

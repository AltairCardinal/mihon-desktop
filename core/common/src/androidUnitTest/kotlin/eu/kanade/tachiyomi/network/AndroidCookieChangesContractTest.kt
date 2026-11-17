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
}

package mihon.desktop.reader

import mihon.domain.reader.session.EncodedPageRef
import mihon.domain.reader.session.ReaderPageId

// Only the public, versioned photo URLs emitted by this extension are interchangeable.
// Never rewrite a request URL or drop unknown query parameters from another source.
private const val JINMAN_SOURCE_ID = 6286738698187452081L
private val photoUrl = Regex("""https://([a-z0-9.-]+)/media/photos/([0-9]+)/([0-9]{5})\.webp\?t=[0-9]{10}""")
private val numberedNode = Regex("""cdn-msp[0-9]*""")
private val legacyPhotoMirrors = listOf(
    "cdn-msp.jmdanjonproxy.xyz",
    "cdn-msp2.jmdanjonproxy.vip",
    "cdn-msp3.jmdanjonproxy.vip",
    "cdn-msp.jmapiproxy3.cc",
    "cdn-msp.jmdanjonproxy.vip",
    "cdn-msp12.jmdanjonproxy.xyz",
    "cdn-msp2.jmapiproxy3.cc",
    "cdn-msp3.jmapiproxy3.cc",
    "cdn-msp.jmapiproxy1.cc",
    "cdn-msp3.jmapiproxy1.cc",
    "cdn-msp.18comic.vip",
    "tencent.jmdanjonproxy.xyz",
)
private val numberedDomains = legacyPhotoMirrors.filter { numberedNode.matches(it.substringBefore('.')) }
    .map { it.substringAfter('.') }.toSet()

private fun isPhotoMirror(host: String): Boolean = host in legacyPhotoMirrors ||
    (numberedNode.matches(host.substringBefore('.')) && host.substringAfter('.') in numberedDomains)

internal fun DesktopReaderEncodedPageStore.sourceCacheRef(
    context: DesktopReaderChapterContext,
    pageId: ReaderPageId,
    imageUrl: String,
): EncodedPageRef {
    if (context.sourceId != JINMAN_SOURCE_ID) return cacheRef(pageId, imageUrl)
    val match = photoUrl.matchEntire(imageUrl) ?: return cacheRef(pageId, imageUrl)
    val (host, photo, number) = match.destructured
    if (!isPhotoMirror(host) || context.chapterUrl != "/photo/$photo/" ||
        number.toInt() != pageId.sourcePageIndex + 1
    ) {
        return cacheRef(pageId, imageUrl)
    }
    val path = imageUrl.substringAfter(host)
    // Use a deterministic order even across concurrent sessions. Reuse a legacy file in place
    // (also for forced refresh) without moving a leased file or enumerating the cache directory.
    val mirrors = (legacyPhotoMirrors.asSequence() + host).distinct()
    return cacheRef(pageId, "jinman:$path", mirrors.map { "https://$it$path" })
}

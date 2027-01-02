package mihon.desktop.reader

import mihon.domain.reader.session.EncodedPageRef
import mihon.domain.reader.session.ReaderPageId

// Only the public, versioned photo URLs emitted by this extension are interchangeable.
// Never rewrite a request URL or drop unknown query parameters from another source.
private const val JINMAN_SOURCE_ID = 6286738698187452081L
private val photoUrl = Regex("""https://([a-z0-9.-]+)/media/photos/([0-9]+)/([0-9]{5})\.webp\?t=[0-9]{10}""")
private val photoMirrors = listOf(
    "cdn-msp.jmdanjonproxy.xyz",
    "cdn-msp2.jmdanjonproxy.vip",
    "cdn-msp3.jmdanjonproxy.vip",
    "cdn-msp.jmapiproxy3.cc",
    "cdn-msp.jmdanjonproxy.vip",
    "cdn-msp12.jmdanjonproxy.xyz",
    "cdn-msp2.jmapiproxy3.cc",
    "cdn-msp.jmapiproxy1.cc",
    "cdn-msp3.jmapiproxy1.cc",
    "cdn-msp.18comic.vip",
)

internal fun DesktopReaderEncodedPageStore.sourceCacheRef(
    context: DesktopReaderChapterContext,
    pageId: ReaderPageId,
    imageUrl: String,
): EncodedPageRef {
    if (context.sourceId != JINMAN_SOURCE_ID) return cacheRef(pageId, imageUrl)
    val (host, photo, number) = photoUrl.matchEntire(imageUrl)?.destructured ?: return cacheRef(pageId, imageUrl)
    if (host !in photoMirrors || context.chapterUrl != "/photo/$photo/" ||
        number.toInt() != pageId.sourcePageIndex + 1
    ) {
        return cacheRef(pageId, imageUrl)
    }
    val path = imageUrl.substringAfter(host)
    // Use a deterministic order even across concurrent sessions. Reuse a legacy file in place
    // (also for forced refresh) without moving a leased file or enumerating the cache directory.
    return cacheRef(pageId, "jinman:$path", photoMirrors.asSequence().map { "https://$it$path" })
}

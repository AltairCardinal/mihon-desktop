---
title: Current features
description: What this independent fork adds to Mihon, and where the current boundaries are.
---

# Current features

This is the single current feature guide for this fork. It focuses on what Mihon Desktop adds to the upstream Mihon experience; it is not a complete manual for every inherited feature.

::: info Public documentation baseline · October 13, 2026
The initial guide carries forward the repository’s already-public README and guides. It describes the early development source baseline, **not a public release or a new acceptance decision**. Future feature changes enter this guide only after the project owner explicitly accepts them. [See the documentation history](./changelog.md).
:::

| Addition | Desktop | This fork’s Android app |
| --- | --- | --- |
| Desktop reading | Windows is the primary target; macOS has a build entrypoint | Android remains a companion platform |
| Two-page reading | Manual pairing and image-edge-assisted spread matching | Two-page reading and manual pairing |
| Multi-device sync | Compatible builds share a GitHub-backed sync space | Compatible builds join the same space |
| Author following and discovery | Follow authors and explore works from configured sources | Shared author behavior; interface and results depend on platform and sources |
| Work language information | Metadata-based identification and manual correction in the author archive | Broader language filtering remains a development direction |

**Android downloaded-chapter opening:** The accepted Android candidate `0.19.4-aex.118` opens downloaded chapters with the B9 reader optimizations. Chapter page lists become available before whole-chapter image-header inspection, and reading reuses unchanged page facts and chapter lookups. The signed tablet candidate omits the reader timing recorder. Acceptance covers opening latency on the tested Android tablet; timing depends on the device and content.

**Android automatic downloads on synced resume.** Enable **Settings → Downloads → Download new chapters**. When resuming a synced chapter prompts the reader to complete the chapter list, eligible chapters newer than the previously known first chapter enter the download queue. Older gaps are filled in the chapter list only. This behavior was verified on the PCE-W30 tablet.

## Desktop reading {#desktop-reading}

**Moving a window on Windows.** If the title bar is off-screen, hold the left mouse button and drag the main navigation rail or bottom bar to bring the window back. You can start on a navigation button. Dragging keeps the current page open, while a click switches tabs. This works when the window is neither maximized nor full-screen.

**Windows mouse wheel page turns.** In the reader's **General** settings, turn off **Animate page transitions** to switch pages without a horizontal slide when using the mouse wheel in a paged reading mode.

**Online reading on Windows.** The reader loads visible pages before starting new background image requests. If a page fails or is still loading after 8 seconds, select **Retry** on that page. The reader uses the original URL when the source provides only a direct image link.

**Reusing cached pages on Windows.** When Jinman Tiantang switches between recognized image hosts, the reader can reuse a cached copy of the same page and image version. A new version or an unfamiliar host may require another download.

**Searching within a source on Windows.** Open a source and select the magnifying glass, then press `Ctrl+V`. An empty field also offers a paste button. If the clipboard has no readable text, the app prompts you to try again. Press Enter to search.

**Site verification in Windows global search.** When several language sources in one extension use the same site, you’ll see at most one verification prompt for that site per search, even if you cancel. Choose **Open website** to open the site for the source that requested verification. Verification applies only in that browser window and does not automatically retry the search.

**Windows global search:** Opening global search focuses the text field. Entering with a work title or another keyword places the caret at the end without opening search history, so typing appends to the keyword. Clicking the field explicitly can open history; entering with an empty query opens existing history. Manual caret positions and selections survive refocusing and returning from a work's details, and result updates do not reclaim focus. Choosing a history entry places the caret at the end of the replacement text. Acceptance covers Windows only.

**Windows library download feedback:** Right-click a work to download the next unread chapter or all unread chapters; the menu opens at the click position and avoids window edges. Download feedback appears in a temporary bubble instead of a persistent shelf row. The count includes only newly accepted chapters; a work with no unread chapters reports zero additions and the reason, while already downloaded or queued chapters are distinguished from having no unread chapters. The update-results button follows the update summary on the same row and opens the existing results dialog. This acceptance covers Windows only.

**Windows library categories:** The system default category is labeled **默认** in Simplified Chinese and **default** in English. Hover over the category bar and use the mouse wheel to scroll it horizontally without changing the selected category. Scrolling stops at either end; moving the pointer outside the bar leaves other content's scrolling unchanged. Press and drag a custom category horizontally to reorder it without holding first; clicking still switches categories. Release to save. The default category stays first, the selected category is preserved, and dragging at an edge scrolls the bar. A failed save restores the stored order and shows an error. This drag interaction has been accepted on Windows only.

Mihon’s reading and library experience gains a desktop home. Use the desktop interface to manage your library and downloads, open chapters, and choose a reading mode and direction.

**Try it:** [build a desktop preview](./getting-started.md), add a work through a configured source or local library, then open a chapter.

**Android and Windows chapter entry:** turning across a chapter boundary enters the previous chapter at its last page or the next chapter at its first page, without inheriting the outgoing chapter's page index. The reader toolbar's previous/next chapter buttons open the target chapter at its first page. Opening a read chapter starts at its first page; unread chapters retain their continuation position. The accepted Android tablet and Windows candidates are recorded in the [change history](./changelog.md); this does not establish macOS runtime acceptance.

**Windows startup feedback:** launch the packaged EXE to see a dark Mihon card with a starting message and an accent strip while the application initializes. The card is positioned at the center of the work area on the monitor containing the mouse pointer before it first becomes visible; launching from a secondary monitor no longer flashes it on the primary monitor first. It closes automatically when the first application window opens. The card appears after JVM/AWT initialization and is a static waiting indicator, not a progress percentage. Startup timing depends on the machine; restoring a maximized window can still leave a brief gap before its content is presented. This feature is accepted for Windows packaged builds only; the main window retains its existing saved-position behavior.

**Android and Windows reader settings:** Reader settings → Reading mode separates **Follow default** from **Customize** and shows the active default in a summary card. Horizontal reading offers Auto, Single page and Double page, with left/right direction cards; Auto follows the reading area aspect ratio and keeps either direction. Vertical reading offers Continuous scrolling or Page by page. Single-page image checkboxes, including splitting wide pages, are available when horizontal reading is actually single-page, including Auto; they are hidden and inactive in two-page layout, with their values preserved. The global default reading mode is a summary row that opens the full settings dialog. Image scaling controls are in Reading mode. Windows hides the E-Ink group in the reader’s General tab. Acceptance covers the Android and Windows candidates, not macOS.

**Huawei display cutout in the Android reader:** In fullscreen, open **Reader settings → General** and turn off **Show content in cutout area** to leave a margin along the edge with the cutout. When Android provides no cutout data for the built-in display, the reader can use Huawei's cutout geometry to place that margin in portrait, landscape, and their reverse orientations. This fallback was verified on the MatePad Pro 13.2 (PCE-W30).

**Windows reader preparation:** The accepted Windows reader candidate reduces repeated preparation when opening chapters while preserving image quality, page order, and normal page turning. The observed speed depends on the device and content; this change does not establish a stable opening-time improvement.

**Chapter range selection (Windows and Android):** In a work’s chapter multi-select toolbar, use **Select range** to fill the visible interval between the first and last selected chapters in the current display order. The button changes to a dashed icon and **Undo range selection**; press it again to restore the previous selection and range anchor. Undo is available only for the immediately preceding range fill. Manual selection, select all, inverse selection, changes to the visible chapter identities or order, and leaving the detail page clear it. A range fill that changes nothing creates no undo. Ordinary progress or metadata refreshes retain undo when selection and visible order stay unchanged.

**Manga details and chapter list:** The chapter list provides native dynamic scrollbars in both dual-pane and single-pane layouts, highlighting on scroll or hover. When the floating "Continue" action button is visible in the bottom-right corner, the list automatically maintains an 88dp bottom clearance so the final chapter row remains completely clear of the button when scrolled to the end.

**Opening a work in the browser on Windows** — On the details page, use the right arrow in the action row to find **Open in browser**. This opens the source’s page for the work in your default browser. It also works with sources such as BookLive that use the work’s metadata to generate the link. If the source cannot provide a URL, the row hides the link actions.

**Android manga detail buttons:** Swipe the action row to browse buttons. When you release, the row slows to a stop with the next button fully visible. A quick flick can reveal several buttons. Long-press and drag a button to move it, or tap **Sort** at the end of the row to open the edit panel.

**Chapter action feedback:** On Windows, successful or skipped chapter actions on the manga detail page no longer show the success/skip/failure count snackbar. Failure feedback and the optional Add to library action remain available.

**Windows batch read status:** Select chapters on the manga detail page to mark them read or unread, or use the action to mark the chapters below the current position as read. The normal path writes the selected chapter states in one batch. An explicit command is preserved even when the local state already matches, so it can carry the user's sync intent. If the batch fails, individual retries report the actual successful and failed chapters; marking unread resets reading progress. This does not promise a fixed completion time on every device.

**Windows reader zoom:** Reader settings → General offers **Double tap to zoom** for the active reading mode. Long strip and paged modes remember separate global choices, both off by default. When enabled, double-clicking enlarges the page around the pointer. Double-clicking a zoomed page restores its default scale even when enlargement is off.

**Windows batch bookmarks:** On the manga detail page, select chapters and choose **Bookmark chapter** or **Unbookmark chapter** to update them as a batch. A mixed selection adds bookmarks only to chapters that do not already have one; selecting only bookmarked chapters removes their bookmarks. Normal additions and removals use one batch write. If the batch fails, chapters are retried individually and failed items remain selected for retry. Successful operations keep the existing quiet feedback. This acceptance covers Windows; it does not establish Android or macOS acceptance or a fixed completion time on every device.

**Reader toolbar shortcut:** While the reader viewport has keyboard focus, press **Space** to show or hide the top and bottom toolbars together without changing the page or chapter. This applies to all desktop reading modes, including left-to-right, right-to-left, automatic and Webtoon, with single-page or two-page layouts. This shortcut was accepted on Windows; native operation on other platforms is outside this acceptance.

**Desktop fullscreen reader mode:** Press **F11** or click the fullscreen button to the left of the Settings button in the top reader bar to enter or exit fullscreen mode. Upon entering fullscreen, a corner tutorial bubble reminds the user of the F11 shortcut and automatically dismisses after 3 seconds (and is permanently suppressed once acknowledged). In fullscreen, the top and bottom navigation bars are hidden by default and reveal when the cursor hovers near the top edge (≤ 48dp) or bottom edge (within 80dp), hiding again when the pointer leaves. Pressing **Esc** exits fullscreen mode.

**Windows comic continuity:** The displayed comic remains visible through fullscreen switches, including automatic single-page/two-page layout changes. Entering and exiting fullscreen in the accepted Windows reader case no longer produces the reported vertical jumps, black/white flashes, or top-left white block. Other platforms and fallback transitions that cannot retain a frame are outside this acceptance.

**Source image downloads and access errors:** Windows queued chapter downloads preserve the source’s image request, including its headers, client and custom request method/body. Retry a failed chapter from the download queue after switching to the updated build. HTTP 403 means access was denied and is no longer presented as a login requirement; HTTP 401 retains the login prompt. Source network configuration failures remain visible instead of silently sending a fallback request. The shared Android error mapping also distinguishes these statuses. The accepted Windows candidate and the limits of the Android and browser checks are recorded in the [change history](./changelog.md).

**Windows source-detail refresh:** Open the work details and use **Retry** or refresh after a failure. A source returning a detail URL without the original query parameters no longer causes an identity-conflict error; metadata updates remain attached to the original work and its full URL. Existing chapter, reading-progress and download associations are retained. Accepted on Windows preview `0.11.24.6.7b4cf6d`; unavailable sources can still fail.

**Platform boundaries:** Windows is the primary desktop development and validation target. The repository also maintains a macOS build entrypoint; macOS preview builds require the source and output directories to be on an APFS volume. Linux desktop packaging and acceptance are not configured. A successful preview build does not establish release readiness.

## Two-page reading and spread matching {#two-page-reading}

**Android initial loading feedback:** Opening an online or undownloaded chapter shows a centered loading indicator from the reader's initial frame, including when opening the reader from a cold start. Once the current page slots have their loading feedback ready, the reader hands over to those indicators without a blank gap. Retrying an initial failure restores loading feedback; intentional empty slots do not show artificial loading indicators. Acceptance covers Android candidate `0.19.4-aex.139 / vc157`.

Read adjacent pages side by side, display landscape pages, and adjust pairing manually when a cover or page sequence shifts the layout.

**Try it:** open a chapter, select two-page reading, and inspect the page order. If a pair is wrong, adjust it manually in the reader. Use a chapter you know well to compare the result with the intended spread.

**Android reading direction:** Reader settings → Reading mode offers **Double page (right to left)** and **Double page (left to right)**. In Simplified Chinese these appear as **双页式（从右到左）** and **双页式（从左到右）**. Page placement and navigation follow the selected direction. Older clients that do not recognize the new left-to-right two-page setting fall back to single-page left-to-right when reading its saved work setting.

**Android spread matching** works in horizontal Auto and Double page modes. Turn on **Auto Spread Matching** to let the reader compare margins, lines and shading across the seam. It can keep a spread together even when the two halves differ in tone or the margins suggest a different pairing. The setting persists when you reopen the reader. You can still adjust severely cropped or misaligned scans by hand.

**Android tap navigation** turns the page on finger lift when you switch off **Double tap to zoom** under **Reader settings → General** in paged mode. Each quick tap in a page-turn zone counts separately. Single and double pages share this setting. Webtoon mode has its own switch. Pinch zoom and the menu zone’s tap confirmation still work as before.

**Desktop assistance:** image-edge information from adjacent pages helps identify spreads. This is an aid to pairing, not a guarantee that every scan or layout can be recognized. Manual adjustment remains part of the reading workflow.

**Windows pairing continuity:** in the accepted Windows reader case, reaching the same chapter position by forward or backward turns, jumping, or reopening keeps the same page pairing. Known pairing guides the page layout; background matching preserves the displayed page and its partner. Two-page reading, landscape pages, manual adjustment, zoom, and reading progress remain available. This Windows acceptance does not establish Android or macOS runtime acceptance.

**Retrying one page in a Windows spread.** Use **Retry** on the slow or failed page. The other page stays in place, and you keep your reading position. A retry still depends on the source and your connection.

**Windows zoomed panning:** after zooming in, drag the comic to inspect its edges. In single-page and two-page reading, extra blank space on any side is limited to one third of the reading viewport's corresponding width or height. Two-page reading uses the whole spread's outer edges. Movement stops at the limit and responds immediately when reversed; changing the zoom or window size recalculates the limit. Unavoidable margins around small images are retained without allowing further outward movement. This acceptance covers Windows desktop reading only.

**Android online two-page swipes:** with automatic matching enabled, repeated forward and reverse swipes remain available while images load, without the confirmed one-direction lock or backward turn. The project owner accepted Android aex.137 / vc155 on 2026-11-13. This acceptance covers Android; it does not extend the fix to other platforms.

**Android internal empty slots:** in the accepted tablet two-page case, confirmed empty slots inside a chapter display white paper with a pale gray editor logo. The paper follows the spread when zooming and panning; the opposite slot at the chapter opening or ending stays unfilled. Manual boundaries keep an adjacent portrait remainder in a half-page slot instead of unexpectedly centering it. An already decoded image repaints when its page becomes visible, allowing loading feedback to finish. Acceptance covers Android aex.143 / code 161, without a universal loading-time guarantee.

**Android boundary:** this fork’s Android reader supports two-page reading and manual pairing. Android automatic matching is available in the accepted reader settings and continuity scope; complete recognition of all layouts is not guaranteed.

**Android rapid page turns:** in the accepted downloaded two-page tablet case, preparation follows each selected page during a swipe, so two quick forward turns followed by two reverse turns no longer wait for the intermediate animation to settle. Loading indicators clear after the images are drawn. Preparation remains limited to the current two images and two images on either side; this does not guarantee the same latency for every device or chapter. The accepted review follow-up also preserves reverse navigation when late image geometry updates the selected empty slot.


**Accepted Android reader improvements:** Settings → Reader → **Ripple on page change** offers **Classic (stepped)**, **Scheme A (smooth)** and the retained **Clean (no shadow)** option for single-page and two-page reading. Existing explicit preferences are preserved. Original tiled two-page images stay joined across the tested odd viewport sizes and resize-back cases; the delivered Android candidate passed emulator pixel checks. Physical e-ink refresh behavior depends on the device.

**Windows immediate page turns:** prepared incoming pages redraw when exposed, avoiding the confirmed blank frame during instant single-page and two-page turns. Switching automatic matching preserves reading continuity; a valid regrouping is not itself an error. This does not extend acceptance to macOS or guarantee every scan is matched correctly.

## Multi-device favorites and reading progress {#multi-device-sync}

A dedicated **private GitHub repository** backs a sync space shared by compatible desktop and Android builds of this fork.

The documented sync scope is:

- Manga favorites and their saved dates. When devices know different dates for the same favorite, the earliest known date wins. Existing favorites with a saved date are included automatically on the first eligible sync after upgrading.
- Followed authors.
- Chapter read status.
- Reading position.

**Try it:** connect GitHub from the sync panel on one device, create or join a sync space, then connect a compatible build on the other device to the same space. Use the panel’s status and feedback to follow the operation.

**Sync panel on Windows and Android**

One progress bar covers preparation, item processing, and final checks. The item count advances within each batch, and the bar reaches 100% when the run finishes successfully. Start, pause, and resume show immediate feedback. After a successful run, the panel shows when it last synchronized and gives pending work prominence when there is any. Temporary network or service interruptions are retried automatically. If the app verifies that the saved authorization can no longer be renewed, the panel offers GitHub reconnection and resumes the blocked sync once access returns.

**Accepted Windows behavior:** the panel opens immediately while connection checks continue. Locally stored cancellation conflicts remain visible during those checks and in setup results; choosing to keep or cancel one item on this device applies directly, without a confirmation dialog or waiting for GitHub. Batch decisions still require confirmation. Download batches awaiting system confirmation are separate from these manual decisions. Active sync sessions renew renewable GitHub credentials automatically; revoked authorization still requires reconnecting.

**Accepted Windows sync recovery:** old blocked merge tasks resume automatically without a repair click, preserving saved decisions and confirmations. After a database restore, already published upload batches are confirmed against their original remote content without publishing them again; temporary network failures are retried automatically. Confirmed keep/cancel decisions finish locally, including recovery of old saved decisions that left a batch awaiting confirmation. Retry timing and newly confirmed counts describe the current attempt while overall progress is retained. Saved content awaiting local or source recovery is distinguished from transport and validation issues, with diagnostics retained for invalid data. Closing the app hides its window promptly while safe cleanup keeps the profile locked until it finishes.

**Compatibility boundary:** upstream Mihon for Android does not implement this fork’s sync protocol. Use compatible builds from this repository on both devices.

**Content boundary:** downloaded chapter images are not synchronized. Each device still needs access to its reading content. Sync is for the documented library and reading state, not a transfer of every application file.

## Author following and new-work discovery {#authors-and-discovery}

Follow authors and explore their works, including versions found in different sources. Discovery checks configured sources periodically for newly found works associated with followed authors.

**Try it:** open the author archive, follow an author, and browse the works and source versions found for that author. Keep the relevant sources configured so that discovery can search them.

**Discovery boundary:** results depend on each source’s search capability and author metadata. This is not a universal catalog or a promise to find every work. Different names, incomplete credits, and inconsistent source data can affect matching.

## Work language information {#work-language}

The project identifies language information from source metadata, tags, and text in titles or descriptions. The desktop author archive also lets you correct language information manually.

**Try it:** inspect a work’s language information in the desktop author archive and correct it when the available metadata is misleading.

**Recognition boundary:** this is metadata-based identification. It does **not** inspect text inside page images with OCR, and a source’s language does not always establish the language of a particular edition.

**Filtering boundary:** more complete language filtering is a development direction. This baseline does not claim uniform, finished filtering across every library, search, author, and platform surface.

## Other adaptations and additions {#other-additions}

These smaller additions are documented in the repository’s existing guides.

| Capability | Entry point and boundary | Details |
| --- | --- | --- |
| Desktop download location | Settings → Downloads → Download directory. Changes take effect after restarting; existing downloads are not moved automatically. | [Storage and manual migration](https://github.com/AltairCardinal/mihon-desktop/blob/main/docs/desktop-download-directory.md) |
| Desktop network routing | Settings → Network, with per-extension overrides for requests using Mihon-managed clients. Routes to direct access, system policy, or a configured proxy; it does not manage proxy subscriptions or nodes. | [Network routing design and limits](https://github.com/AltairCardinal/mihon-desktop/blob/main/docs/architecture/desktop-network-routing.md) |
| External-browser source verification | Open the browser from source verification, complete the site challenge, and explicitly import the current domain’s clearance cookie. The optional helper reads only that domain’s clearance value on request. | [Cookie Helper usage and permissions](https://github.com/AltairCardinal/mihon-desktop/blob/main/browser-extension/mihon-cookie-helper/README.md) |
| Missing-extension suggestions | The extensions screen can suggest missing extensions associated with library favorites, with individual or batch installation flows. Availability depends on configured repositories and platform installation rules. | [Delivery record and platform boundaries](https://github.com/AltairCardinal/mihon-desktop/blob/main/docs/2026-09-17-extension-install-suggestions-handoff.md) |
| Upcoming chapter estimates | Open Upcoming from the desktop Updates screen. Expected dates are predictions, not guaranteed publication schedules. | [Documented desktop differences](https://github.com/AltairCardinal/mihon-desktop/blob/main/docs/MIHON_ANDROID_DESKTOP_FEATURE_IMPLEMENTATION_COMPARISON.md#desktop-产品差异) |
| Desktop Webtoon auto-scroll | Enable auto-scroll and choose its speed in reader settings for Webtoon reading. This guide does not claim matching Android support. | [Documented desktop differences](https://github.com/AltairCardinal/mihon-desktop/blob/main/docs/MIHON_ANDROID_DESKTOP_FEATURE_IMPLEMENTATION_COMPARISON.md#desktop-产品差异) |
| Android extension compatibility | Global search and source loading report recognized extension interface incompatibilities for the affected source, retain available extension identity/version, and let healthy sources continue. Includes support for the coroutine interface used by Zerobyw 1.6.2. This does not guarantee arbitrary future interfaces or isolate plugin-managed threads/JNI. | [Accepted candidate and limits](https://github.com/AltairCardinal/mihon-desktop/blob/main/docs/evidence/android-extension-reader-integrated-candidate-2026-11-06.md) |
| Desktop extension compatibility | The APK-to-JAR compatibility layer adapts supported Android extension behavior for desktop. It does not guarantee that every Android extension can run. | [Documented desktop differences](https://github.com/AltairCardinal/mihon-desktop/blob/main/docs/MIHON_ANDROID_DESKTOP_FEATURE_IMPLEMENTATION_COMPARISON.md#desktop-产品差异) |
| Desktop input and system integration | Keyboard and mouse interaction, wide layouts, and desktop file/directory and clipboard integration adapt the app to desktop workflows. Platform support varies by operation. | [Platform comparison](https://github.com/AltairCardinal/mihon-desktop/blob/main/docs/MIHON_ANDROID_DESKTOP_FEATURE_IMPLEMENTATION_COMPARISON.md) |


### In-app feedback, private screenshots and temporary diagnostics {#feedback}

On the accepted Android and Windows candidates, open Settings/About → Report a problem. Choose a category to get an editable template; only the reader category adds source/work/chapter/page fields. Switching categories asks before replacing an edited draft. Device information is selected by default and can be removed; the category, description and selected device summary are public, while attached logs and screenshots are private to maintainers.

Select up to two local PNG/JPEG images. Processing, final JPEG preview and removal are visible; encoded images are at most 1920 pixels on the long edge and 512 KiB each. Images are prepared locally and are sent only with final submission. There is no built-in redaction editor; check private information before submitting.

Temporary diagnostics explicitly record one selected category. Leave the form to reproduce, return to the current-process draft, switch categories with confirmation, or stop recording immediately. Canceling or a failed submission leaves recording enabled; the next accepted report stops it. Storage problems are shown rather than reported as successful capture. These changes are documented for Android and Windows, not macOS.

## Where the project is heading {#direction}

The project’s five directions remain Windows reading, smarter two-page matching, reliable multi-device continuity, author-centered discovery, and better language identification and filtering.

Work in progress may exist in code, design documents, or prototypes before it appears here. Those artifacts are not evidence of owner acceptance or a public release. See [how accepted changes update these docs](./contributing.md#accepted-documentation) and the [changelog](./changelog.md).

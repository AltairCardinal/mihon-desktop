import android.graphics.Bitmap;
import android.graphics.Rect;
import java.io.*;
import java.util.*;
import kotlin.Pair;
import mihon.domain.reader.*;
import mihon.domain.reader.session.ReaderChapterId;
import mihon.domain.reader.session.ReaderPageId;
import tachiyomi.decoder.ImageDecoder;

/** Real JPEG -> project JNI codec -> shared regions, original sampler and reader frame. No Activity or GPU. */
final class NativeLayoutBench {
    private final LayoutBench.Window window;
    private final String folder;
    private long bytes;
    private int regions, opens;
    private SharedDualPageSession session;
    private ReaderDualPageViewportTicket ticket;
    private final ReaderDualPageIdentity identity;
    private final Map<ReaderPageId, ReaderPageFact> headers = new LinkedHashMap<>();

    NativeLayoutBench(LayoutBench.Window window, String folder) {
        this.window = window;
        this.folder = folder;
        List<ReaderDualPageContentIdentity> content = new ArrayList<>();
        for (int i = 0; i < 178; i++) {
            ReaderPageId page = new ReaderPageId(new ReaderChapterId(7), i);
            content.add(new ReaderDualPageContentIdentity(page, "slot-" + i, SeamBench.NONE, SeamBench.NORMAL));
            // An unobserved prefix, a synthetic portrait header at 174 and the real wide boundary at 175.
            if (i == 173) headers.put(page, window.headers.get(window.ids.get(1)));
            if (i == 174) headers.put(page, new ReaderPageFact(ReaderPageFactState.SPREAD, 1500, 1282,
                SeamBench.NONE, SeamBench.NORMAL, ReaderPageSideHint.UNKNOWN));
            if (i > 174) headers.put(page, window.headers.get(window.ids.get(i - 174)));
        }
        identity = new ReaderDualPageIdentity(1, 1, content);
    }

    private List<Integer> readEdge(ImageDecoder decoder, List<Pair<Integer, Integer>> points) {
        Integer[] values = new Integer[points.size()];
        for (ReaderBoundedSamplingRegion region : ReaderBoundedSamplingRegionKt.boundedReaderSamplingRegions(
                points, decoder.getWidth(), decoder.getHeight(), 1024 * 1024, 2)) {
            PixelBounds b = region.getBounds();
            Bitmap image = Objects.requireNonNull(decoder.decode(
                new Rect(b.getX(), b.getY(), b.getX() + b.getWidth(), b.getY() + b.getHeight()), 1));
            try {
                regions++;
                image.setPremultiplied(false);
                for (int i : region.getPointIndices()) {
                    Pair<Integer, Integer> p = points.get(i);
                    values[i] = image.getPixel(p.getFirst() - b.getX(), p.getSecond() - b.getY());
                }
            } finally {
                image.recycle();
            }
        }
        return Arrays.asList(values);
    }

    private ReaderOriginalPageSamples read(int index) throws IOException {
        opens++;
        try (InputStream in = new FilterInputStream(new FileInputStream(new File(folder, "p" + index))) {
            public int read() throws IOException {
                int result = in.read();
                if (result >= 0) bytes++;
                return result;
            }
            public int read(byte[] dst, int off, int count) throws IOException {
                int result = in.read(dst, off, count);
                if (result > 0) bytes += result;
                return result;
            }
        }) {
            ImageDecoder decoder = Objects.requireNonNull(ImageDecoder.Companion.newInstance(in, false, null));
            try {
                ReaderPageFact header = window.headers.get(window.ids.get(index));
                LayoutBench.check(decoder.getWidth() == header.getWidth() && decoder.getHeight() == header.getHeight());
                ReaderOriginalPageSamplingPlan p = SeamBench.plan(decoder.getWidth(), decoder.getHeight());
                return p.samples(readEdge(decoder, p.getLeft()), readEdge(decoder, p.getRight()));
            } finally {
                decoder.recycle();
            }
        }
    }

    private ReaderDualPageFrame present(String stage) {
        bytes = regions = opens = 0;
        if (stage.equals("jpegOpen")) {
            session = new SharedDualPageSession(identity, LayoutBench.RTL, identity.getPageIds().get(175),
                null, 4096, 4096, 4);
            session.configure(LayoutBench.RTL, true);
            headers.forEach((id, fact) -> LayoutBench.check(session.acceptFact(session.requestFact(id), fact)));
        } else {
            LayoutBench.check(session.navigate(stage.equals("jpegNext")));
            LayoutBench.check(session.releaseViewport(ticket));
        }
        ReaderPageId target = session.getLocation().getPageId();
        try {
            while (true) {
                ReaderPairingCertification proof = session.certifyPairing(target);
                if (proof instanceof ReaderPairingCertification.Certified) break;
                List<ReaderPageId> needed = ReaderPairingPrefetchPlan.INSTANCE.classify(proof, identity.getPageIds(),
                    session::originalAnalysis, 0, Collections.emptySet()).getRealMissing();
                LayoutBench.check(!needed.isEmpty() && opens + needed.size() <= 3);
                for (ReaderPageId page : needed) {
                    int index = page.getSourcePageIndex() - 174;
                    LayoutBench.check(index >= 1 && index <= 3);
                    LayoutBench.check(session.acceptOriginalAnalysis(session.requestOriginalAnalysis(page),
                        headers.get(page), read(index)));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ticket = Objects.requireNonNull(session.captureCertifiedViewport(target));
        return Objects.requireNonNull(session.frame(ticket));
    }

    static void measure(LayoutBench.Window w, String folder, int warmup, int rounds) {
        NativeLayoutBench run = new NativeLayoutBench(w, folder);
        for (int i = -warmup; i < rounds; i++) {
            for (String stage : Arrays.asList("jpegOpen", "jpegNext", "jpegBack")) {
                LayoutBench.timed(stage, i, 1, k -> run.present(stage));
                ReaderDualPageFrame frame = (ReaderDualPageFrame) SeamBench.sink;
                int target = run.session.getLocation().getPageId().getSourcePageIndex() + 1;
                // The harness acknowledges the frame outside the timer so navigate() sees drawn slots.
                // No screen is rendered and there are no user progress or persistence callbacks.
                for (ReaderPageId id : frame.getUnit().getPageIds()) LayoutBench.check(run.session.preparePage(run.ticket, id));
                LayoutBench.check(run.session.reportDrawn(run.ticket, new LinkedHashSet<>(frame.getUnit().getPageIds())));
                if (i >= 0) {
                    StringBuilder slots = new StringBuilder();
                    for (ReaderDualPageSlot slot : frame.getUnit().getSlots()) {
                        if (slots.length() > 0) slots.append('+');
                        slots.append(1 + slot.getPageId().getSourcePageIndex()).append('-').append(slot.getPosition());
                    }
                    System.out.println(stage + "-frame," + i + "," + target + "," + slots + "," + frame.getBlankPaperSlot()
                        + "," + run.bytes + "," + run.opens + "," + run.regions);
                }
            }
            LayoutBench.check(run.session.releaseViewport(run.ticket));
            run.session.close();
        }
    }
}

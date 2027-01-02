import java.io.*;
import java.util.*;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import mihon.domain.reader.*;
import mihon.domain.reader.session.ReaderChapterId;
import mihon.domain.reader.session.ReaderPageId;

/** The same inputs exercise the session's complete plan, finite proof and physical frame on both VMs. */
public final class LayoutBench {
    static final ReaderDirection RTL = ReaderDirection.RTL;
    static final ReaderPageFact WIDE = new ReaderPageFact(ReaderPageFactState.SPREAD, 1600, 1200,
        SeamBench.NONE, SeamBench.NORMAL, ReaderPageSideHint.UNKNOWN);
    static final ReaderOriginalPageSamples EMPTY = new ReaderOriginalPageSamples(ReaderPageSideHint.UNKNOWN, null);
    static final ReaderPairingSettings SETTINGS = new ReaderPairingSettings(RTL, true, Collections.emptySet(),
        Collections.emptySet(), ReaderChapterOpeningMode.AUTO, 0);

    static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    static List<String[]> rows(String folder, String name) throws IOException {
        List<String[]> result = new ArrayList<>();
        try (BufferedReader in = SeamBench.reader(folder, name)) {
            in.readLine();
            String line;
            while ((line = in.readLine()) != null) result.add(line.split("\t"));
        }
        return result;
    }

    static final class Window {
        final String name;
        final String[] keys;
        final List<ReaderPageId> ids;
        final ReaderDualPageIdentity identity;
        final ReaderSpreadSamplesOwner owner;
        final Map<ReaderPageId, ReaderPageFact> headers = new LinkedHashMap<>();
        final ReaderOriginalPageSamples[] samples;
        final SharedDualPageSession warm;
        final List<ReaderDualPageUnit> units;

        Window(String[] row, Map<String, SeamBench.Page> pages) {
            name = row[0];
            keys = row[3].split(",");
            List<ReaderDualPageContentIdentity> content = new ArrayList<>();
            samples = new ReaderOriginalPageSamples[keys.length];
            for (int i = 0; i < keys.length; i++) {
                ReaderPageId id = new ReaderPageId(new ReaderChapterId(7), i);
                content.add(new ReaderDualPageContentIdentity(id, keys[i], SeamBench.NONE, SeamBench.NORMAL));
                SeamBench.Page p = keys[i].equals("W") ? null : Objects.requireNonNull(pages.get(keys[i]));
                samples[i] = p == null ? EMPTY : p.samples;
                headers.put(id, p == null ? WIDE : new ReaderPageFact(ReaderPageFactState.PORTRAIT, p.w, p.h,
                    SeamBench.NONE, SeamBench.NORMAL, ReaderPageSideHint.UNKNOWN));
            }
            identity = new ReaderDualPageIdentity(1, 1, content);
            ids = identity.getPageIds();
            owner = new ReaderSpreadSamplesOwner(identity, 16);
            warm = open(1);
            for (int i = 0; i < ids.size(); i++) {
                ReaderPageId id = ids.get(i);
                put(warm, i, samples[i]);
                check(owner.acceptOriginal(owner.request(id), warm.pageFact(id), samples[i].getEdges()));
            }
            units = warm.getCanonicalUnits();
            warm.certifyPairing(ids.get(1));
        }

        SharedDualPageSession open(int index) {
            SharedDualPageSession s = new SharedDualPageSession(identity, RTL, ids.get(index), null, 4096, 4096, 4);
            s.configure(RTL, true);
            for (ReaderPageId id : ids) check(s.acceptFact(s.requestFact(id), headers.get(id)));
            return s;
        }

        void put(SharedDualPageSession s, int index, ReaderOriginalPageSamples sample) {
            ReaderPageId id = ids.get(index);
            check(s.acceptOriginalAnalysis(s.requestOriginalAnalysis(id), headers.get(id), sample));
        }

        ReaderCertifiedPairingSegment proof(int i) {
            return ((ReaderPairingCertification.Certified) ReaderPairingCertifier.INSTANCE.certify(
                identity, headers, owner, SETTINGS, ids.get(i))).getSegment();
        }

        ReaderDualPageFrame frame(SharedDualPageSession s, int index) {
            ReaderDualPageViewportTicket ticket = Objects.requireNonNull(s.captureCertifiedViewport(ids.get(index)));
            ReaderDualPageFrame frame = Objects.requireNonNull(s.frame(ticket));
            check(s.releaseViewport(ticket));
            return frame;
        }

        void audit() throws ReflectiveOperationException {
            for (int i = 1; i < ids.size(); i++) {
                ReaderPageId id = ids.get(i);
                ReaderCertifiedPairingSegment proof = proof(i);
                SharedDualPageSession s = open(i);
                Set<Integer> loaded = new LinkedHashSet<>();
                int passes = 0;
                while (true) {
                    ReaderPairingCertification result = s.certifyPairing(id);
                    passes++;
                    if (result instanceof ReaderPairingCertification.Certified) {
                        check(((ReaderPairingCertification.Certified) result).getSegment().getUnit().equals(proof.getUnit()));
                        break;
                    }
                    Set<Integer> want = new LinkedHashSet<>();
                    for (ReaderPairingFactNeed need : ((ReaderPairingCertification.NeedFacts) result).getFacts()) {
                        want.add(need.getPageId().getSourcePageIndex());
                        if (need.getSecondPageId() != null) want.add(need.getSecondPageId().getSourcePageIndex());
                    }
                    want.removeAll(loaded);
                    check(!want.isEmpty());
                    for (int k : want) put(s, k, samples[k]);
                    loaded.addAll(want);
                }
                ReaderDualPageFrame actual = frame(s, i);
                check(actual.getUnit().equals(proof.getUnit()) && units.contains(actual.getUnit()));
                String slots = actual.getUnit().getSlots().stream().map(slot ->
                    (slot.getPageId().getSourcePageIndex() + 1) + "-" + slot.getPosition()).collect(Collectors.joining("+"));
                ReaderPairingCertificationMetrics m = s.getCertificationMetrics();
                Object supported = "NA", score = "NA";
                if (i + 1 < ids.size()) {
                    ReaderEdgeAnalysisEvidence.Computed e = (ReaderEdgeAnalysisEvidence.Computed)
                        owner.edgeAnalysis(id, ids.get(i + 1), RTL);
                    score = e.getScore();
                    // The frozen v2 jar predates this field. Keep reflection outside timed loops.
                    if (e.getAlgorithmVersion() >= 3) supported = e.getClass().getMethod("getMarginContinuity").invoke(e);
                }
                System.out.println(name + "," + (i + 1) + "," + samples[i].getSideHint() + "," + slots + ","
                    + actual.getBlankPaperSlot() + "," + actual.getUnit().getSingleReason() + ","
                    + (i - proof.getFirstIndex()) + "," + proof.getScanSteps() + "," + proof.getDependentPageIds().size()
                    + "," + passes + "," + loaded.size() + "," + m.getEntries() + "," + m.getMemoHits()
                    + "," + m.getEngineRuns() + "," + m.getReadValuesChecked() + "," + m.getScanStepsExecuted()
                    + "," + m.getEvictions() + "," + m.getOversizedBypasses() + "," + score + "," + supported);
                s.close();
            }
        }

        Object run(String stage) {
            switch (stage) {
                case "memo": return warm.certifyPairing(ids.get(1));
                case "proof": case "ordinary": case "conflict": return proof(1);
                case "turn":
                    int next = warm.getLocation().getPageId().equals(ids.get(1)) ? ids.size() - 1 : 1;
                    check(warm.goToPage(ids.get(next), next > 1));
                    return frame(warm, next);
                case "session":
                    SharedDualPageSession s = open(1);
                    for (int i = 1; i < ids.size(); i++) put(s, i, samples[i]);
                    ReaderDualPageFrame f = frame(s, 1);
                    s.close();
                    return f;
                default: throw new AssertionError(stage);
            }
        }
    }

    static void timed(String stage, int round, int n, IntFunction<Object> operation) {
        long alloc = SeamBench.counter(false), cpu = SeamBench.counter(true);
        long start = System.nanoTime();
        for (int k = 0; k < n; k++) SeamBench.sink = operation.apply(k);
        long elapsed = System.nanoTime() - start;
        long endCpu = SeamBench.counter(true), endAlloc = SeamBench.counter(false);
        if (round >= 0) System.out.println(stage + "," + round + "," + n + "," + elapsed + ","
            + (cpu < 0 || endCpu < cpu ? -1 : endCpu - cpu) + "," + (alloc < 0 || endAlloc < alloc ? -1 : endAlloc - alloc));
    }

    public static void main(String[] args) throws Exception {
        Map<String, SeamBench.Page> pages = new HashMap<>();
        for (String[] row : rows(args[1], "pages.tsv")) pages.put(row[0], new SeamBench.Page(row));
        List<Window> windows = new ArrayList<>(), ordinary = new ArrayList<>(), conflicts = new ArrayList<>();
        for (String[] row : rows(args[1], "layouts.tsv")) {
            Window w = new Window(row, pages);
            windows.add(w);
            if (w.name.endsWith("-ordinary") || w.name.endsWith("-alternating")) ordinary.add(w);
            if (w.name.contains("veto") || w.name.equals("al-incident")) conflicts.add(w);
        }
        if (args[0].equals("audit")) {
            System.out.println("id,page,hint,slots,blank,reason,lookbehind,steps,dependencies,passes,loaded,entries,hits,runs,checked,coldSteps,evictions,bypasses,nextScore,marginContinuity");
            for (Window w : windows) w.audit();
            return;
        }
        int warmup = Integer.parseInt(args[2]), rounds = Integer.parseInt(args[3]);
        System.out.println("stage,round,ops,elapsedNs,cpuNs,bytes");
        if (args[0].equals("native")) {
            NativeLayoutBench.measure(windows.stream().filter(w -> w.name.equals("al-incident")).findFirst().get(),
                args[1], warmup, rounds);
            return;
        }
        List<SeamBench.Edge> edges = new ArrayList<>();
        for (String[] row : rows(args[1], "cases.tsv")) edges.add(new SeamBench.Edge(row, pages));
        String[] stages = {"ordinary", "conflict", "proof", "memo", "session", "turn", "publish"};
        for (int i = -warmup; i < rounds; i++) {
            for (int j = 0; j < stages.length; j++) {
                String stage = stages[(j + i + warmup) % stages.length];
                if (stage.equals("publish")) {
                    timed(stage, i, 4 * edges.size(), k -> edges.get(k % edges.size()).run(stage));
                    continue;
                }
                List<Window> selected = stage.equals("ordinary") ? ordinary : stage.equals("conflict") ? conflicts : windows;
                int loops = stage.equals("session") || stage.equals("turn") ? 2 : 12;
                timed(stage, i, loops * selected.size(), k -> selected.get(k % selected.size()).run(stage));
            }
        }
    }
}

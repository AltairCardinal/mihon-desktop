import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import kotlin.Pair;
import mihon.domain.reader.*;
import mihon.domain.reader.session.ReaderChapterId;
import mihon.domain.reader.session.ReaderPageId;

/** Same driver against an unmodified domain jar on HotSpot and against its D8 output on ART. */
public final class SeamBench {
    static final ReaderImageOrientation NORMAL = ReaderImageOrientation.NORMAL;
    static final PageRotation NONE = PageRotation.NONE;
    static final ReaderDirection RTL = ReaderDirection.RTL;
    static final ReaderPageId A = new ReaderPageId(new ReaderChapterId(11), 0);
    static final ReaderPageId B = new ReaderPageId(A.getChapterId(), 1);
    static final ReaderDualPageIdentity ID = new ReaderDualPageIdentity(1, 1, Arrays.asList(
        new ReaderDualPageContentIdentity(A, "first", NONE, NORMAL),
        new ReaderDualPageContentIdentity(B, "second", NONE, NORMAL)));
    static volatile Object sink;

    static ReaderOriginalPageSamplingPlan plan(int w, int h) {
        return ReaderOriginalPageSampling.INSTANCE.plan(w, h, NORMAL, NONE);
    }

    static void coordinates(String size) {
        String[] dims = size.split("x");
        ReaderOriginalPageSamplingPlan p = plan(Integer.parseInt(dims[0]), Integer.parseInt(dims[1]));
        StringBuilder row = new StringBuilder(size);
        for (List<Pair<Integer, Integer>> points : Arrays.asList(p.getLeft(), p.getRight())) {
            for (Pair<Integer, Integer> xy : points) row.append(' ').append(xy.getFirst()).append(',').append(xy.getSecond());
        }
        System.out.println(row);
    }

    static final class Page {
        final int w, h;
        final ReaderOriginalPageSamplingPlan plan;
        final List<Integer> left, right;
        final ReaderOriginalPageSamples samples;
        final ReaderPageFact fact;

        Page(String[] row) {
            w = Integer.parseInt(row[1]);
            h = Integer.parseInt(row[2]);
            plan = plan(w, h);
            byte[] rgb = Base64.getDecoder().decode(row[3]);
            List<Integer> pixels = new ArrayList<>(rgb.length / 3);
            for (int i = 0; i < rgb.length; i += 3) {
                pixels.add(0xff000000 | ((rgb[i] & 255) << 16) | ((rgb[i + 1] & 255) << 8) | (rgb[i + 2] & 255));
            }
            left = pixels.subList(0, plan.getLeft().size());
            right = pixels.subList(left.size(), pixels.size());
            samples = plan.samples(left, right);
            fact = new ReaderPageFact(ReaderPageFactState.PORTRAIT, w, h, NONE, NORMAL, samples.getSideHint());
        }
    }

    static final class Edge {
        final String id;
        final Page a, b;
        final ReaderDirection direction;
        final ReaderSpreadSamplesOwner owner = new ReaderSpreadSamplesOwner(ID, 16);

        Edge(String[] row, Map<String, Page> pages) {
            id = row[0];
            direction = ReaderDirection.valueOf(row[5]);
            a = Objects.requireNonNull(pages.get(row[6]));
            b = Objects.requireNonNull(pages.get(row[7]));
            put(B, b, b.samples);
            put(A, a, a.samples);
            if (!Objects.equals(score(), cached().getScore())) throw new AssertionError(id + " owner mismatch");
        }

        void put(ReaderPageId id, Page page, ReaderOriginalPageSamples samples) {
            if (!owner.acceptOriginal(owner.request(id), page.fact, samples.getEdges())) throw new AssertionError(this.id);
        }

        Double score() {
            return SharedSpreadMatching.INSTANCE.score(a.samples.getEdges(), b.samples.getEdges(), direction);
        }

        ReaderEdgeAnalysisEvidence.Computed cached() {
            return (ReaderEdgeAnalysisEvidence.Computed) owner.edgeAnalysis(A, B, direction);
        }

        Object run(String stage) {
            switch (stage) {
                case "samples": return b.plan.samples(b.left, b.right);
                case "score": return score();
                case "lookup": return cached();
                case "publish":
                    put(B, b, b.samples);
                    return owner;
                case "pipeline":
                    ReaderOriginalPageSamples sample = plan(b.w, b.h).samples(b.left, b.right);
                    put(B, b, sample);
                    return cached();
                default: throw new AssertionError(stage);
            }
        }
    }

    // These counters are outside nanoTime. ART's runtime counter includes other threads.
    static long counter(boolean cpu) {
        try {
            if (System.getProperty("java.vm.name").equals("Dalvik")) {
                Class<?> d = Class.forName("android.os.Debug");
                if (cpu) return (long) d.getMethod("threadCpuTimeNanos").invoke(null);
                return Long.parseLong((String) d.getMethod("getRuntimeStat", String.class)
                    .invoke(null, "art.gc.bytes-allocated"));
            }
            Object bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null);
            if (cpu) return (long) Class.forName("java.lang.management.ThreadMXBean").getMethod("getCurrentThreadCpuTime").invoke(bean);
            return (long) Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", long.class)
                .invoke(bean, Thread.currentThread().getId());
        } catch (Exception e) {
            return -1;
        }
    }

    static void measure(List<Edge> cases, int warmup, int rounds, int repeats) {
        String[] stages = {"samples", "score", "publish", "lookup", "pipeline"};
        System.out.println("stage,round,ops,elapsedNs,cpuNs,bytes");
        for (int i = -warmup; i < rounds; ++i) {
            for (int j = 0; j < stages.length; ++j) {
                String stage = stages[(j + i + warmup) % stages.length];
                int loops = stage.equals("pipeline") ? repeats : repeats * 4;
                long allocated = counter(false);
                long cpu = counter(true);
                long start = System.nanoTime();
                for (int k = 0; k < loops; ++k) {
                    for (Edge edge : cases) sink = edge.run(stage);
                }
                long elapsed = System.nanoTime() - start;
                long time = counter(true);
                long total = counter(false);
                if (i >= 0) {
                    System.out.println(stage + "," + i + "," + cases.size() * loops + "," + elapsed + ","
                        + (cpu < 0 || time < cpu ? -1 : time - cpu) + ","
                        + (allocated < 0 || total < allocated ? -1 : total - allocated));
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("coords")) {
            for (int i = 1; i < args.length; i++) coordinates(args[i]);
            return;
        }
        Map<String, Page> pages = new HashMap<>();
        List<Edge> cases = new ArrayList<>();
        try (BufferedReader in = reader(args[1], "pages.tsv")) {
            in.readLine();
            String line;
            while ((line = in.readLine()) != null) {
                String[] row = line.split("\t");
                if (pages.put(row[0], new Page(row)) != null) throw new AssertionError(row[0]);
            }
        }
        try (BufferedReader in = reader(args[1], "cases.tsv")) {
            in.readLine();
            String line;
            while ((line = in.readLine()) != null) cases.add(new Edge(line.split("\t"), pages));
        }
        if (cases.isEmpty()) throw new AssertionError("empty set");
        if (args[0].equals("score")) {
            System.out.println("id,score,first,second,version");
            for (Edge e : cases) {
                System.out.println(e.id + "," + e.score() + "," + e.a.samples.getSideHint() + ","
                    + e.b.samples.getSideHint() + "," + e.cached().getAlgorithmVersion());
            }
        } else if (args[0].equals("bench")) {
            measure(cases, Integer.parseInt(args[2]), Integer.parseInt(args[3]), Integer.parseInt(args[4]));
        } else throw new IllegalArgumentException(args[0]);
    }

    static BufferedReader reader(String folder, String name) throws IOException {
        return new BufferedReader(new InputStreamReader(new FileInputStream(new File(folder, name)), StandardCharsets.UTF_8));
    }
}

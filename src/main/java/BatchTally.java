import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

// Nsawam Cannery: nightly production tally.
// Reads the day's shift logs in parallel, one file per production line per shift, and
// totals the shippable cases each line produced. Quality-hold cases are counted apart,
// because held stock cannot be shipped yet, and the held runs are written to a report
// for the morning shift.
public class BatchTally {

    static final Path DEFAULT_DATA_DIR = Paths.get("data");
    static final Path DEFAULT_REPORT = Paths.get("held-runs.csv");
    static final int THREADS = 8;

    // Counts every log reader opened and closed. StressHarness reports them.
    static final AtomicInteger READERS_OPENED = new AtomicInteger();
    static final AtomicInteger READERS_CLOSED = new AtomicInteger();

    private final Path dataDir;

    BatchTally(Path dataDir) {
        this.dataDir = dataDir;
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        Path dataDir = args.length > 0 ? Paths.get(args[0]) : DEFAULT_DATA_DIR;
        Path report = args.length > 1 ? Paths.get(args[1]) : DEFAULT_REPORT;
        new BatchTally(dataDir).runOnce(report);
    }

    // Read one log file and return its shippable totals, held cases and held runs.
    FileResult processFile(Path f) throws IOException {
        Map<String, Long> shippable = new HashMap<>();
        long heldCases = 0;
        List<HeldRun> heldRuns = new ArrayList<>();
        try (BufferedReader r = openLog(f)) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split(",");
                String key = p[0];
                String id = p[1];
                RecordType type = RecordType.valueOf(p[2]);
                long value = Long.parseLong(p[3]);
                heldCases += switch (type) {
                    case STANDARD -> {
                        shippable.merge(key, value, Long::sum);
                        yield 0L;
                    }
                    case QUALITY_HOLD -> {
                        heldRuns.add(new HeldRun(key, RunId.parse(id), value));
                        yield value;
                    }
                };
            }
        }
        return new FileResult(shippable, heldCases, heldRuns);
    }

    TallyResult tally(int threads) throws IOException, InterruptedException {
        List<Path> files = listData();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<FileResult>> futures = new ArrayList<>();
            for (Path f : files) futures.add(pool.submit(() -> processFile(f)));

            Map<String, Long> totals = new HashMap<>();
            long heldCases = 0L;
            Set<HeldRun> heldRuns = new HashSet<>();
            for (int i = 0; i < futures.size(); i++) {
                Path f = files.get(i);
                FileResult part;
                try {
                    part = futures.get(i).get();
                } catch (ExecutionException e) {
                    pool.shutdownNow();
                    switch (e.getCause()) {
                        case IOException io -> throw new IOException(f + ": " + io, io);
                        case RuntimeException re -> throw new IllegalStateException(f + ": " + re, re);
                        case Error err -> throw err;
                        case Throwable t -> throw new IllegalStateException(f + ": " + t, t);
                    }
                }
                part.shippable().forEach((line, cases) -> totals.merge(line, cases, Long::sum));
                heldCases += part.heldCases();
                heldRuns.addAll(part.heldRuns());
            }
            return new TallyResult(totals, heldCases, heldRuns);
        } finally {
            shutdownAndAwaitTermination(pool);
        }
    }

    void runOnce(Path report) throws IOException, InterruptedException {
        // A failed night must leave no list rather than yesterday's.
        Files.deleteIfExists(report);
        TallyResult result = tally(THREADS);
        System.out.println("Shippable cases per line:");
        result.totals().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> System.out.println("  " + e.getKey() + ": " + e.getValue()));
        System.out.println("Held cases: " + result.heldCases()
                + " (" + result.heldRuns().size() + " held runs)");
        System.out.println("Grand shippable total: " + result.grand());
        writeHeldRuns(result.heldRuns(), report);
        System.out.println("Held runs can be viewed in " + report);
    }

    // Writes the held-run list for the morning shift. The list goes to a temp file first
    // and is moved into place in one step, so the report is never seen half-written.
    static void writeHeldRuns(Set<HeldRun> heldRuns, Path report) throws IOException {
        StringBuilder text = new StringBuilder("line,run,cases\n");
        heldRuns.stream().sorted(HeldRun.SHIFT_ORDER).forEach(h ->
                text.append(h.line()).append(',').append(h.runId()).append(',').append(h.cases()).append('\n'));
        Path dir = report.toAbsolutePath().getParent();
        if (dir == null) throw new IllegalArgumentException("report path has no parent folder: " + report);
        Path tmp = Files.createTempFile(dir, "held-runs", ".tmp");
        try {
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, report, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static BufferedReader openLog(Path f) throws IOException {
        BufferedReader in = Files.newBufferedReader(f);
        READERS_OPENED.incrementAndGet();
        return new BufferedReader(in) {
            @Override public void close() throws IOException {
                READERS_CLOSED.incrementAndGet();
                super.close();
            }
        };
    }

    List<Path> listData() throws IOException {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dataDir, "*.log")) {
            for (Path p : ds) out.add(p);
        }
        return out;
    }

    static void shutdownAndAwaitTermination(ExecutorService pool) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(1, TimeUnit.MINUTES)) {
                pool.shutdownNow();
                if (!pool.awaitTermination(1, TimeUnit.MINUTES)) {
                    System.err.println("Worker pool did not terminate");
                }
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}

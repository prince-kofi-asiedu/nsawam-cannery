import java.io.IOException;
import java.nio.file.Files;

// Runs the tally many times against data/ and compares each result with data/EXPECTED.txt.
// Usage: StressHarness [runs] [threads], default 200 runs on 16 threads.
public class StressHarness {

    public static void main(String[] args) throws IOException, InterruptedException {
        int runs = args.length > 0 ? Integer.parseInt(args[0]) : 200;
        int threads = args.length > 1 ? Integer.parseInt(args[1]) : 16;
        String[] e = Files.readString(BatchTally.DEFAULT_DATA_DIR.resolve("EXPECTED.txt")).trim().split(",");
        long expGrand = Long.parseLong(e[0]), expScalar = Long.parseLong(e[1]);
        int expWarnings = Integer.parseInt(e[2]);
        BatchTally.READERS_OPENED.set(0);
        BatchTally.READERS_CLOSED.set(0);
        int wrong = 0, crashedRuns = 0, shown = 0;
        for (int i = 0; i < runs; i++) {
            TallyResult result;
            try {
                result = new BatchTally(BatchTally.DEFAULT_DATA_DIR).tally(threads);
            } catch (IOException | RuntimeException ex) {
                crashedRuns++;
                if (shown++ < 10) System.out.println("run " + i + ": a worker thread crashed (" + ex.getMessage() + ")");
                continue;
            }
            long heldCases = result.heldCases();
            long grand = result.grand();
            long heldRunsSize = result.heldRuns().size();
            boolean bad = grand != expGrand || heldCases != expScalar || heldRunsSize != expWarnings;
            if (bad) {
                wrong++;
                if (shown++ < 10) {
                    System.out.println("run " + i + ": grand " + grand + " (expected " + expGrand + "), held cases "
                            + heldCases + " (expected " + expScalar + "), held-run notes " + heldRunsSize
                            + " (expected " + expWarnings + ")");
                }
            }
        }
        System.out.println("--- " + runs + " runs on " + threads + " threads: " + wrong + " wrong, "
                + crashedRuns + " with a crashed worker, " + (runs - wrong - crashedRuns) + " correct");
        System.out.println("--- log readers opened: " + BatchTally.READERS_OPENED.get()
                + ", closed: " + BatchTally.READERS_CLOSED.get());
    }
}

import java.util.Comparator;

public record HeldRun(String line, String runId, long cases) {

    static final Comparator<HeldRun> SHIFT_ORDER = Comparator.comparing(HeldRun::line)
            .thenComparingInt(HeldRun::shift)
            .thenComparingInt(HeldRun::run);

    // A run ID is <line>-S<shift>-<run>, for example LINE_A-S12-3.
    int shift() {
        String[] parts = runId.split("-");
        return Integer.parseInt(parts[parts.length - 2].substring(1));
    }

    int run() {
        String[] parts = runId.split("-");
        return Integer.parseInt(parts[parts.length - 1]);
    }
}

import java.util.Comparator;

public record HeldRun(String line, RunId runId, long cases) {

    static final Comparator<HeldRun> SHIFT_ORDER = Comparator.comparing(HeldRun::line)
            .thenComparingInt(h -> h.runId().shift())
            .thenComparingInt(h -> h.runId().run());
}

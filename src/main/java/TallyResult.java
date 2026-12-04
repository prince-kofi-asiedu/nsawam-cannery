import java.util.Map;
import java.util.Set;

public record TallyResult(Map<String, Long> totals, long heldCases, Set<HeldRun> heldRuns) {
    long grand() {
        return totals.values().stream().mapToLong(Long::longValue).sum();
    }
}

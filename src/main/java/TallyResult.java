import java.util.Set;
import java.util.Map;

public record TallyResult(Map<String, Long> totals, long heldCases, Set<String> warnings) {
    long grand() {
        return totals.values().stream().mapToLong(Long::longValue).sum();
    }
}

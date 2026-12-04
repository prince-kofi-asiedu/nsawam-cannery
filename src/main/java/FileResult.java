import java.util.List;
import java.util.Map;

public record FileResult(Map<String, Long> shippable, long heldCases, List<HeldRun> heldRuns) {}


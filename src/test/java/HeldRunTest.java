import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class HeldRunTest {

    @Test
    void shiftOrder_sortsByLineThenShiftThenRunNumerically() {
        List<HeldRun> runs = List.of(
                new HeldRun("LINE_B", RunId.parse("LINE_B-S1-1"), 1),
                new HeldRun("LINE_A", RunId.parse("LINE_A-S10-1"), 1),
                new HeldRun("LINE_A", RunId.parse("LINE_A-S2-10"), 1),
                new HeldRun("LINE_A", RunId.parse("LINE_A-S2-5"), 1));

        List<String> sorted = runs.stream().sorted(HeldRun.SHIFT_ORDER).map(h -> h.runId().text()).toList();

        assertEquals(List.of("LINE_A-S2-5", "LINE_A-S2-10", "LINE_A-S10-1", "LINE_B-S1-1"), sorted);
    }
}

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class HeldRunTest {

    @Test
    void shiftOrder_sortsByLineThenShiftThenRunNumerically() {
        List<String> sorted = List.of("LINE_B-S1-1", "LINE_A-S10-1", "LINE_A-S2-10", "LINE_A-S2-5").stream()
                .map(id -> new HeldRun(id.substring(0, 6), RunId.parse(id), 1))
                .sorted(HeldRun.SHIFT_ORDER)
                .map(h -> h.runId().text())
                .toList();

        assertEquals(List.of("LINE_A-S2-5", "LINE_A-S2-10", "LINE_A-S10-1", "LINE_B-S1-1"), sorted);
    }
}

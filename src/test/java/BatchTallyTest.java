import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BatchTallyTest {

    @TempDir
    Path dir;

    @Test
    void processFile_goodLines() throws IOException {
        Path log = Files.writeString(dir.resolve("LINE_A_shift01.log"), """
                LINE_A,LINE_A-S1-1,STANDARD,100
                LINE_A,LINE_A-S1-2,STANDARD,50
                LINE_B,LINE_B-S1-1,STANDARD,70
                LINE_A,LINE_A-S1-3,QUALITY_HOLD,30
                """);

        FileResult result = new BatchTally(dir).processFile(log);

        assertEquals(Map.of("LINE_A", 150L, "LINE_B", 70L), result.shippable());
        assertEquals(30, result.heldCases());
        assertEquals(List.of(new HeldRun("LINE_A", RunId.parse("LINE_A-S1-3"), 30)), result.heldRuns());
    }

    @ParameterizedTest
    @ValueSource(strings = {"LINE_A,LINE_A-S1-1,STANDARD", "LINE_A,LINE_A-S1-1,STANDARD,abc"})
    void processFile_malformedLine_throws(String line) throws IOException {
        Path log = Files.writeString(dir.resolve("bad.log"), line + "\n");

        assertThrows(RuntimeException.class, () -> new BatchTally(dir).processFile(log));
    }

    @Test
    void writeHeldRuns_writesSortedCsvAndReplacesOldReport() throws IOException {
        Path report = Files.writeString(dir.resolve("report.csv"), "yesterday's list\n");
        Set<HeldRun> heldRuns = Set.of(
                new HeldRun("LINE_B", RunId.parse("LINE_B-S1-4"), 60),
                new HeldRun("LINE_A", RunId.parse("LINE_A-S10-2"), 45),
                new HeldRun("LINE_A", RunId.parse("LINE_A-S2-7"), 80));

        BatchTally.writeHeldRuns(heldRuns, report);

        assertEquals(List.of(
                "line,run,cases",
                "LINE_A,LINE_A-S2-7,80",
                "LINE_A,LINE_A-S10-2,45",
                "LINE_B,LINE_B-S1-4,60"), Files.readAllLines(report));
        try (Stream<Path> files = Files.list(dir)) {
            assertEquals(List.of(report), files.toList());
        }
    }

    @Test
    void tally_perLineTotalsMatchGenerator() throws IOException, InterruptedException {
        Map<String, Long> expected = Files.readAllLines(BatchTally.DEFAULT_DATA_DIR.resolve("EXPECTED_LINES.txt"))
                .stream()
                .map(row -> row.split(","))
                .collect(Collectors.toMap(row -> row[0], row -> Long.parseLong(row[1])));

        TallyResult result = new BatchTally(BatchTally.DEFAULT_DATA_DIR).tally(BatchTally.THREADS);

        assertEquals(expected, result.totals());
    }
}

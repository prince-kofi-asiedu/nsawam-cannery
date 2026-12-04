import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

// Writes the sample shift logs into data/ and the correct answer into data/EXPECTED.txt.
// The seed is fixed, so the same data comes out every time.
public class DataGenerator {

    private static final int FILES = 150;
    private static final int RECORDS_PER_FILE = 60;

    public static void main(String[] args) throws IOException {
        Path data = BatchTally.DEFAULT_DATA_DIR;
        Files.createDirectories(data);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(data, "*.log")) {
            for (Path p : ds) Files.delete(p);
        }
        Random rnd = new Random(42);
        long expectedGrand = 0, expectedHeldCases = 0;
        Set<String> expectedWarnings = new HashSet<>();
        for (int i = 0; i < FILES; i++) {
            StringBuilder sb = new StringBuilder();
            String lineId = "LINE_" + (char) ('A' + (i % 3));
            int shift = i / 3 + 1;
            for (int j = 0; j < RECORDS_PER_FILE; j++) {
                String runId = lineId + "-S" + shift + "-" + (j + 1);
                long cases = 40 + rnd.nextInt(121);
                if (rnd.nextInt(12) == 0) {
                    sb.append(lineId).append(',').append(runId).append(",QUALITY_HOLD,").append(cases).append('\n');
                    expectedHeldCases += cases;
                    expectedWarnings.add("Held: " + cases + " cases on " + lineId + ", run " + runId);
                } else {
                    sb.append(lineId).append(',').append(runId).append(",STANDARD,").append(cases).append('\n');
                    expectedGrand += cases;
                }
            }
            Files.writeString(data.resolve(String.format("%s_shift%02d.log", lineId, shift)), sb.toString());
        }
        Files.writeString(data.resolve("EXPECTED.txt"),
                expectedGrand + "," + expectedHeldCases + "," + expectedWarnings.size() + "\n");
        System.out.println("Generated " + FILES + " files. Expected: grand total " + expectedGrand
                + ", held cases " + expectedHeldCases + ", " + expectedWarnings.size() + " held-run notes.");
    }
}

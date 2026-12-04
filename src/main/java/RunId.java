import java.util.regex.Matcher;
import java.util.regex.Pattern;

// A run ID is <line>-S<shift>-<run>, for example LINE_A-S12-3.
public record RunId(String text, int shift, int run) {

    private static final Pattern FORMAT = Pattern.compile(".+-S(\\d{1,9})-(\\d{1,9})");

    static RunId parse(String text) {
        Matcher m = FORMAT.matcher(text);
        if (!m.matches()) throw new IllegalArgumentException("bad run ID: " + text);
        return new RunId(text, Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
    }

    @Override public String toString() {
        return text;
    }
}

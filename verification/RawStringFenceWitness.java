package dev.oreslang.parser;

import java.util.regex.Pattern;

/** Executable scanner refinement check, independent regex oracle, no compiler claims. */
public final class RawStringFenceWitness {
    private static final char[] ALPHABET = {'\'', '"', '`', '|', '\\', 'a', '\n'};
    private static final char[] QUOTES = {'\'', '"', '`'};
    private static final Pattern[][] ORACLES = new Pattern[3][3];
    private static long comparisons;
    private static long accepted;
    private static long rejected;

    static {
        for (int q = 0; q < 3; q++) {
            for (int n = 1; n <= 3; n++) {
                ORACLES[q][n - 1] = Pattern.compile(Pattern.quote("" + QUOTES[q] + "|".repeat(n)) + "(?!\\|)");
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void compare(String body) {
        for (int q = 0; q < 3; q++) for (int n = 1; n <= 3; n++) {
            String prefix = "|".repeat(n) + QUOTES[q];
            String source = prefix + body;
            var match = ORACLES[q][n - 1].matcher(body);
            boolean found = match.find();
            require(RawStringFence.quoteOffset(source, 0) == n, "opener");
            try {
                var span = RawStringFence.scan(source, 0, n);
                require(found, "unexpected close");
                require(span.payloadStart() == prefix.length(), "payload start");
                require(span.payloadEnd() == prefix.length() + match.start(), "payload end");
                require(span.end() == prefix.length() + match.end(), "end");
                accepted++;
            } catch (IllegalArgumentException e) {
                require(!found && e.getMessage().startsWith("E_UNTERMINATED_RAW_STRING"), "unexpected rejection");
                rejected++;
            }
            comparisons++;
        }
    }

    private static void visit(String body, int remaining) {
        compare(body);
        if (remaining != 0) for (char c : ALPHABET) visit(body + c, remaining - 1);
    }

    public static void main(String[] args) {
        visit("", 6);
        require(comparisons == 1235313 && accepted == 39753 && rejected == 1195560, "census");
        for (char q : QUOTES) for (int n : new int[]{1, 2, 31, 32}) {
            String fence = "|".repeat(n);
            String payload = q + fence + "|\r\n\uD83D\uDE00\\${x}";
            String source = "prefix " + fence + q + payload + q + fence + " suffix";
            int start = 7;
            var span = RawStringFence.scan(source, start, RawStringFence.quoteOffset(source, start));
            require(source.substring(span.payloadStart(), span.payloadEnd()).equals(payload), "payload integrity");
            require(source.substring(span.end()).equals(" suffix"), "suffix integrity");
        }
        String tooLong = "|".repeat(33) + "'x'" + "|".repeat(33);
        try {
            RawStringFence.scan(tooLong, 0, 33);
            throw new AssertionError("accepted oversized fence");
        } catch (IllegalArgumentException e) {
            require(e.getMessage().startsWith("E_RAW_FENCE_LIMIT"), "limit diagnostic");
        }
        require(RawStringFence.quoteOffset("|>", 0) == -1, "pipeline");
        require(RawStringFence.quoteOffset("|x|", 0) == -1, "lambda");
        System.out.printf("RAW_FENCE_SCANNER_PASS comparisons=%d accepted=%d rejected=%d boundary=15%n", comparisons, accepted, rejected);
    }
}

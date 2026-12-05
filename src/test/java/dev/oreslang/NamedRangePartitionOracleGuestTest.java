package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Direct guest differential against signed comparison, not interval normalization. */
final class NamedRangePartitionOracleGuestTest {
    private static final long[] CUTS = {
        Long.MIN_VALUE + 1, -4294967297L, -1, 0, 1, 4294967297L, Long.MAX_VALUE - 1
    };
    private static final long[] SUBJECTS = {
        Long.MIN_VALUE, Long.MIN_VALUE + 1, -4294967297L, -4294967296L, -1, 0, 1,
        4294967296L, 4294967297L, Long.MAX_VALUE - 1, Long.MAX_VALUE
    };
    private static final int[][] ORDERS = {
        {0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
    };
    private static final String[] OPS = {"Below", "Exactly", "Above"};
    private static final String DECL = "define enum P as Below(int limit) -> on < limit "
        + "Exactly(int x) -> on x Above(int limit) -> on > limit end ";

    @Test void allArmOrdersAgreeWithSignedComparison() throws Exception {
        int checks = 0;
        for (long cut : CUTS) {
            var src = new StringBuilder(DECL);
            for (int i = 0; i < ORDERS.length; i++) {
                src.append("fnc classify_").append(i).append("(int x): int { return match<int> x over ");
                for (int arm : ORDERS[i]) {
                    src.append("P.").append(OPS[arm]).append("(").append(cut)
                        .append(") -> ").append(arm).append("; ");
                }
                src.append("end; } ");
            }
            src.append("pub fnc main(): void { ");
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < ORDERS.length; i++) {
                for (long subject : SUBJECTS) {
                    src.append("stdio.println(classify_").append(i).append("(")
                        .append(subject).append(")); ");
                    expected.add(Integer.toString(Integer.signum(Long.compare(subject, cut)) + 1));
                    checks++;
                }
            }
            src.append("return; }");
            String guest = src.toString();
            OwnershipChecker.check(TypeChecker.check(Parser.parse(guest)));
            var out = new ByteArrayOutputStream();
            try (Context ctx = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
                ctx.eval(Source.newBuilder(OresLanguage.ID, guest, "named-range-partition.ores")
                    .mimeType(OresLanguage.MIME_TYPE).build());
            }
            assertEquals(expected, out.toString(StandardCharsets.UTF_8).lines().toList(), "cut=" + cut);
        }
        assertEquals(462, checks);
    }
}

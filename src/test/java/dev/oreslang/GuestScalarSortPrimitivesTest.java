package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

/** Guest-written compare/exchange using existing checked Array<int> operations.
 * This is not admission of Integer.sort or Array.sort and is not native AOT. */
final class GuestScalarSortPrimitivesTest {
    private static String guest(long[] values, boolean descending) {
        StringBuilder source = new StringBuilder("pub fnc main(): void { let mut Array<int> slots = new Array<int>();\n");
        for (long value : values) source.append("slots.add(").append(value).append(");\n");
        for (int pass = 1; pass < values.length; pass++) {
            for (int j = 0; j < values.length - pass; j++) {
                int right = j + 1;
                source.append("if slots.get(").append(j).append(") ")
                    .append(descending ? "<" : ">").append(" slots.get(").append(right).append(") { ")
                    .append("val saved = slots.get(").append(j).append("); ")
                    .append("slots.set(").append(j).append(", slots.get(").append(right).append(")); ")
                    .append("slots.set(").append(right).append(", saved); }\n");
            }
        }
        for (int i = 0; i < values.length; i++) {
            source.append("stdio.stdout.write(slots.get(").append(i).append(")); stdio.stdout.write(\"|\");\n");
        }
        return source.append("return; }").toString();
    }

    private static String oracle(long[] values, boolean descending) {
        long[] expected = values.clone();
        Arrays.sort(expected);
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < expected.length; i++)
            result.append(expected[descending ? expected.length - 1 - i : i]).append('|');
        return result.toString();
    }

    @Test void guestWrittenNetworkUsesCheckedPrimitives() throws Exception {
        long[][] cases = {
            {}, {42}, {3,-1,2,0,-1}, {1,2,3}, {3,2,1}, {7,7,7},
            {Long.MAX_VALUE, Long.MIN_VALUE, 0, -1, 1},
            {Long.MAX_VALUE, Long.MAX_VALUE, Long.MIN_VALUE}
        };
        int executed = 0;
        for (long[] values : cases) for (boolean descending : new boolean[]{false, true}) {
            String program = guest(values, descending);
            TypeChecker.check(Parser.parseStrictAtto(program));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
                context.eval(Source.newBuilder(OresLanguage.ID, program, "guest-scalar-sort.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build());
            }
            assertEquals(oracle(values, descending), out.toString(StandardCharsets.UTF_8), program);
            executed++;
        }
        assertEquals(16, executed);
        System.out.println("JAVA_GUEST_SORT_PRIMITIVES_PASS executed=" + executed);
    }
}

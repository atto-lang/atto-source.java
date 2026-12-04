package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.runtime.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

/** Guest-written compare/exchange using existing checked Array<int> operations.
 * This is not admission of Integer.sort or Array.sort and is not native AOT. */
final class GuestScalarSortPrimitivesTest {
    @TempDir Path directory;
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
            Path file = directory.resolve("sort-" + executed + ".atto");
            Files.writeString(file, program);
            var policy = IsolatePolicy.developer();
            var result = LinkedProgramRunner.runStrictStandaloneAtto(file, policy,
                    RuntimePermissions.fromCapabilities(policy.capabilities()), PermissionCheckMode.COMPILE,
                    ExecutionProfile.parse("jit", "server"), Set.of(), Map.of(), null, out,
                    new ByteArrayOutputStream());
            assertEquals(0, result.exitStatus());
            assertEquals(oracle(values, descending), out.toString(StandardCharsets.UTF_8), program);
            executed++;
        }
        assertEquals(16, executed);
        System.out.println("JAVA_GUEST_SORT_PRIMITIVES_PASS executed=" + executed);
    }
}

package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.runtime.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class BoundedArraySortGuestTest {
    @TempDir Path directory;
    private static String program(long[] values, String operations) {
        StringBuilder s = new StringBuilder("pub fnc main(): void { let mut Array<int> slots = new Array<int>();\n");
        for (long value : values) s.append("slots.add(").append(value).append(");\n");
        s.append(operations).append('\n');
        for (int i = 0; i < values.length; i++) {
            s.append("stdio.stdout.write(slots.get(").append(i).append(")); stdio.stdout.write(\"|\");\n");
        }
        return s.append("return; }").toString();
    }
    private String execute(String name, String source) throws Exception {
        var checked = Parser.parseStrictAtto(source);
        TypeChecker.check(checked);
        OwnershipChecker.check(checked);
        Path file = directory.resolve(name + ".atto");
        Files.writeString(file, source);
        var policy = IsolatePolicy.developer();
        var out = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runStrictStandaloneAtto(file, policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()), PermissionCheckMode.COMPILE,
                ExecutionProfile.parse("jit", "server"), Set.of(), Map.of(), null, out,
                new ByteArrayOutputStream());
        assertEquals(0, result.exitStatus());
        return out.toString(StandardCharsets.UTF_8);
    }
    private static String oracle(long[] values, boolean descending) {
        long[] copy = values.clone(); Arrays.sort(copy);
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < copy.length; i++) s.append(copy[descending ? copy.length - 1 - i : i]).append('|');
        return s.toString();
    }
    @Test void actualGuestCalls() throws Exception {
        long[][] cases = {{}, {42}, {3,-1,2,0,-1}, {3,2,1}, {1,2,3},
                {7,7,7}, {Long.MAX_VALUE,Long.MIN_VALUE,0,-1,1},
                {16,-1,14,0,12,11,10,9,8,7,6,5,4,3,2,Long.MIN_VALUE}};
        int count = 0;
        for (long[] a : cases) for (boolean d : new boolean[]{false,true}) {
            String op = d ? "slots.sort_desc();" : "slots.sort();";
            assertEquals(oracle(a,d), execute("sort-"+count,program(a,op)));
            count++;
        }
        assertEquals("3|2|-7|",execute("repeat",program(new long[]{3,1,2},
                "slots.set(1,-7); slots.sort(); slots.sort_desc();")));
        System.out.println("JAVA_BOUNDED_ARRAY_SORT_PASS guest_runs="+(count+1));
    }
    @Test void staticAdmissionDenials() {
        String[] bad = {
                "let mut Array<int> slots = new Array<int>(); slots.sort(1);",
                "let mut Array<bool> slots = new Array<bool>(); slots.sort();",
                "let mut List<int> slots = new List<int>(); slots.sort();",
                "let mut Array<int> slots = new Array<int>(); val captured = slots.sort;",
                "let Array<int> slots = new Array<int>(); slots.sort();",
                "new Array<int>().sort();",
                "let mut Array<int> slots = new Array<int>(); val borrow mut Array<int> exclusive = rt mut borrow slots; slots.sort(); stdio.stdout.write(exclusive.size);"
        };
        for (String body : bad) {
            String src = "pub fnc main(): void { "+body+" return; }";
            // This is a checked-source denial; a parse failure alone is not evidence.
            var ast = Parser.parseStrictAtto(src);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(ast),body);
        }
        System.out.println("JAVA_BOUNDED_ARRAY_SORT_DENIALS static=7");
    }
    @Test void oversizedRuntimeDenial() {
        long[] a = new long[17];
        for (int i=0;i<a.length;i++) a[i]=a.length-i;
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> execute("oversized",program(a,"slots.sort();")));
        assertTrue(failure.toString().contains("bounded sort requires Array<int> of at most 16 elements"),
                failure::toString);
    }
}

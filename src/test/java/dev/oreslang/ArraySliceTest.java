package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class ArraySliceTest {
    @TempDir Path temp;

    private String run(String body) throws Exception {
        Path source = temp.resolve("ranges.atto");
        Files.writeString(source, """
                fnc width(borrow Slice<int> values, int lo, int hi): int { return values[lo:hi].len(); }
                pub fnc main(): void {
                  val Array<int> a = [10,20,30,40];
                """ + body + " return; }");
        LinkedProgramRunner.validate(source, Map.of());
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(source, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test void halfOpenWindowsAndMethods() throws Exception {
        assertEquals("20\n30\n2\n4\n0\n0\n40\n1\n1\n", run("""
                val Vector<int> v = [10,20,30,40];
                val t = (10,20,30,40);
                val int lo = 1;
                stdio.println(a[lo:3][0]);
                stdio.println(v[:3].get(2));
                stdio.println(t[2:].len());
                stdio.println(a[:].len());
                stdio.println(a[3:1].len());
                stdio.println(a[4:].len());
                stdio.println(t.slice(-2,4)[1]);
                stdio.println(width(a,1,2));
                val tail = a[1:];
                stdio.println(width(tail,0,1));
                """));
    }

    @Test void aStoredWindowPreventsMutationOfItsBackingArray() throws Exception {
        String owner = "let mut Array<int> data = [1,2,3]; ";
        assertEquals("4\n", run(owner + "data.add(4); stdio.println(data.len());"));
        for (String view : new String[]{"data[:]", "data.slice(0,2)", "data[1:][:1]"}) {
            for (String write : new String[]{"data.add(4);", "data.set(0,9);", "data[0] = 9;"}) {
                var failure = assertThrows(RuntimeException.class, () -> run(
                        owner + "val part = " + view + ";" + write + "stdio.println(part.len());"), write);
                assertTrue(failure.toString().contains("BORROW"), failure::toString);
            }
        }
    }

    @Test void boundsAndMutationsAreChecked() {
        for (String expr : new String[]{"a[0:5]", "a[-5:]", "a[:4294967297]", "a[true:]", "a[0:1:2]"})
            assertThrows(RuntimeException.class, () -> run("stdio.println(" + expr + ".len());"), expr);
        for (String write : new String[]{"window[0] = 7;", "window.add(7);", "window.set(0,7);"})
            assertThrows(RuntimeException.class, () -> run("val window = a[:];" + write), write);
    }

}

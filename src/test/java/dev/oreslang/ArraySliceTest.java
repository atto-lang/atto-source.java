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
                fnc width(Slice<int> values, int lo, int hi): int { return values[lo:hi].len(); }
                pub fnc main(): void {
                  val Array<int> a = [10,20,30,40];
                """ + body + " return; }");
        LinkedProgramRunner.validate(source, Map.of());
        var out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(source, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test void indexingTextCountsScalarsAndPreservesCharType() throws Exception {
        assertEquals("42\n", run("""
                val string s = "🌲x🌲";
                val char first = s[0];
                if first == s[2] && first != s[1] { stdio.println(42); }
                """));
        var bounds = assertThrows(Exception.class, () -> run("val string s = \"🌲\"; val char c = s[1];"));
        assertTrue(bounds.toString().contains("outside length"), bounds.toString());
        assertThrows(Exception.class, () -> run("val string s = \"x\"; val int n = s[0];"));
        assertThrows(Exception.class, () -> run("val string s = \"x\"; val char n = s[true];"));
    }

    @Test void halfOpenWindowsAndMethods() throws Exception {
        assertEquals("20\n30\n2\n4\n0\n0\n40\n1\n1\n2\n", run("""
                val Vector<int> v = [10,20,30,40];
                val t = (10,20,30,40);
                val int lo = 1;
                stdio.println(a[lo:3][0]);
                stdio.println(v[:3].get(2).unwrap_or(0));
                stdio.println(t[2:].len());
                stdio.println(a[:].len());
                stdio.println(a[3:1].len());
                stdio.println(a[4:].len());
                stdio.println(t.slice(-2,4)[1]);
                stdio.println(width(a,1,2));
                val tail = a[1:];
                stdio.println(width(tail,0,1));
                stdio.println(width(a[1:],0,2));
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

    @Test void preludeWidthsAndCollectionReads() throws Exception {
        for (String width : new String[]{"int8", "int16", "int32", "int64", "uint8", "uint16", "uint32", "uint64"})
            assertEquals("7\n", run("val " + width + " n = 7; stdio.println(n);"));
        assertEquals("20\n30\n7\ntrue\ntrue\n20\n50\n", run("""
                val FixedArray<int,4> f = [10,20,30,40];
                val v = f[1:3];
                stdio.println(v.first().unwrap_or(0));
                stdio.println(v.last().unwrap_or(0));
                stdio.println(a[:0].get(0).unwrap_or(7));
                stdio.println(v.contains(30));
                stdio.println(a[:0].is_empty());
                val b = v.to_array();
                stdio.println(b[0]);
                let int total = 0;
                for x in v { set total <- total + x; }
                stdio.println(total);
                """));
        assertEquals("30\n", run("stdio.println(a[1:3].get_copy(1).unwrap_or(0));"));
        assertThrows(RuntimeException.class, () -> run("val FixedArray<int,3> f = [1,2];"));
    }

    @Test void exclusiveSliceWritesOnlyItsRange() throws Exception {
        String owner = "let mut Array<int> data = [1,2,3]; ";
        String loan = "val v = data.slice_mut(1,2); ";
        assertEquals("42\n1\n42\n3\n", run(owner + "if true do " + loan
                + "v[0] = 42; stdio.println(v[0]); fi "
                + "stdio.println(data[0]); stdio.println(data[1]); stdio.println(data[2]);"));
        for (String bad : new String[]{"data.add(4);", "data[0] = 9;", "stdio.println(data[1]);",
                "val other = data[:];", "val other = data.slice_mut(0,1);", "v.add(4);", "v[1] = 42;"})
            assertThrows(RuntimeException.class, () -> run(owner + loan + bad + "stdio.println(v[0]);"), bad);
    }

    @Test void boundsAndMutationsAreChecked() {
        for (String expr : new String[]{"a[0:5]", "a[-5:]", "a[:4294967297]", "a[true:]", "a[0:1:2]"})
            assertThrows(RuntimeException.class, () -> run("stdio.println(" + expr + ".len());"), expr);
        for (String write : new String[]{"window[0] = 7;", "window.add(7);", "window.set(0,7);"})
            assertThrows(RuntimeException.class, () -> run("val window = a[:];" + write), write);
    }

}

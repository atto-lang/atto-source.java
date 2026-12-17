package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

/** Actual JVM guest execution. Not allocation or Native Image qualification. */
final class NestedScalarClosureGuestTest {
    @TempDir Path root;
    private record Case(String id, String body) {}
    @TestFactory Stream<DynamicTest> nestedValues() {
        var cases = new Case[]{
            new Case("angle", "const offset = 2; const f = <int> |int x| -> x+offset; return f(f(38));"),
            new Case("bullet", "const offset = 2; const f = int • |int x| -> x+offset; return f(f(18))+f(18);"),
            new Case("order", "const f = <int> |int x,int y| -> x-y; return f(f(50,3),5);"),
            new Case("computed", "const f = <int> |int x| -> x+1; return f(f(4*10));"),
            new Case("shadow", "const x = 99; const f = <int> |int x| -> x+2; return f(f(38));"),
            new Case("deep", "const f = int • |int x| -> x+2; return f(f(f(36)));")
        };
        return Stream.of(cases).map(c -> DynamicTest.dynamicTest(c.id(), () -> {
            Path source = root.resolve(c.id()+".atto");
            Files.writeString(source, "pub fnc main(): int { "+c.body()+" }", StandardCharsets.UTF_8);
            LinkedProgramRunner.validate(source, Map.of());
            for(int repetition=0;repetition<2;repetition++){
                var out = new ByteArrayOutputStream();
                var err = new ByteArrayOutputStream();
                var result = LinkedProgramRunner.runWithExitStatus(source,
                    IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
                assertEquals(42, result.exitStatus(), c.id());
                assertEquals("", out.toString(StandardCharsets.UTF_8));
                assertEquals("", err.toString(StandardCharsets.UTF_8));
            }
        }));
    }
    @TestFactory Stream<DynamicTest> invalidNestedCalls() {
        return Stream.of(
            new Case("unknown", "const f = <int> |int x| -> x; return f(other(42));"),
            new Case("arity", "const f = int • |int x| -> x; return f(f());"),
            new Case("type", "const f = <int> |int x| -> x; return f(f(true));")
        ).map(c -> DynamicTest.dynamicTest(c.id(), () -> {
            Path source=root.resolve(c.id()+".atto");
            Files.writeString(source,"pub fnc main(): int { "+c.body()+" }",StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(source,Map.of()),c.id());
        }));
    }
}

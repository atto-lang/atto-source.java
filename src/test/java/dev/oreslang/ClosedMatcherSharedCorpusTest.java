package dev.oreslang;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;

// Source strings copied verbatim from atto-platform-conformance
// 8b42f191ea69467c9958dcdf19c296aa0b5fedd7, corpus blob 883ba9c7a2935a579e54abc835ee59619c1bae09.
// No rewriting of main, subject, return type, commas or diagnostics.
final class ClosedMatcherSharedCorpusTest {
    @TempDir Path temp;
    private record Fixture(String id,String source,String reject) {}
    private static final Fixture[] CASES={
        new Fixture("first", "const Pattern p = match |x| -> x eq 5 || x eq 4294967301; fnc classify(int v): int { return match<int> v over p -> 42, _ -> 0 end; } pub fnc main(): int { return classify(5); }", null),
        new Fixture("wide", "const Pattern p = match |x| -> x eq 5 || x eq 4294967301; fnc classify(int v): int { return match<int> v over p -> 42, _ -> 0 end; } pub fnc main(): int { return classify(4294967301); }", null),
        new Fixture("miss", "const Pattern p = match |x| -> x eq 5 || x eq 4294967301; fnc classify(int v): int { return match<int> v over p -> 0, _ -> 42 end; } pub fnc main(): int { return classify(6); }", null),
        new Fixture("min", "const Pattern p = match |q| -> q eq -9223372036854775808 || q eq 9223372036854775807; fnc classify(int v): int { return match<int> v over p -> 42, _ -> 0 end; } pub fnc main(): int { return classify(-9223372036854775808); }", null),
        new Fixture("max", "const Pattern p = match |q| -> q eq -9223372036854775808 || q eq 9223372036854775807; fnc classify(int v): int { return match<int> v over p -> 42, _ -> 0 end; } pub fnc main(): int { return classify(9223372036854775807); }", null),
        new Fixture("indexed", "const Pattern[] ps = [on 1,match |q| -> q eq -9223372036854775808 || q eq 7]; fnc classify(int v): int { return match<int> v over ps[0] -> 0, ps[1] -> 42, _ -> 0 end; } pub fnc main(): int { return classify(7); }", null),
        new Fixture("bound64", "const Pattern p = match |v| -> v eq 0 || v eq 1 || v eq 2 || v eq 3 || v eq 4 || v eq 5 || v eq 6 || v eq 7 || v eq 8 || v eq 9 || v eq 10 || v eq 11 || v eq 12 || v eq 13 || v eq 14 || v eq 15 || v eq 16 || v eq 17 || v eq 18 || v eq 19 || v eq 20 || v eq 21 || v eq 22 || v eq 23 || v eq 24 || v eq 25 || v eq 26 || v eq 27 || v eq 28 || v eq 29 || v eq 30 || v eq 31 || v eq 32 || v eq 33 || v eq 34 || v eq 35 || v eq 36 || v eq 37 || v eq 38 || v eq 39 || v eq 40 || v eq 41 || v eq 42 || v eq 43 || v eq 44 || v eq 45 || v eq 46 || v eq 47 || v eq 48 || v eq 49 || v eq 50 || v eq 51 || v eq 52 || v eq 53 || v eq 54 || v eq 55 || v eq 56 || v eq 57 || v eq 58 || v eq 59 || v eq 60 || v eq 61 || v eq -9223372036854775808 || v eq 9223372036854775807; fnc classify(int v): int { return match<int> v over p -> 42, _ -> 0 end; } pub fnc main(): int { return classify(9223372036854775807); }", null),
        new Fixture("foreign-subject", "const Pattern p = match |x| -> y eq 5; pub fnc main(): int { return 42; }", "matcher must compare its own subject"),
        new Fixture("capture", "const Pattern p = match |x| -> x eq y; pub fnc main(): int { return 42; }", "matcher requires signed i64 literal|integer literal|expected integer"),
        new Fixture("duplicate", "const Pattern p = match |x| -> x eq 5 || x eq 5; pub fnc main(): int { return 42; }", "duplicate"),
        new Fixture("overbudget", "const Pattern p = match |x| -> x eq 0 || x eq 1 || x eq 2 || x eq 3 || x eq 4 || x eq 5 || x eq 6 || x eq 7 || x eq 8 || x eq 9 || x eq 10 || x eq 11 || x eq 12 || x eq 13 || x eq 14 || x eq 15 || x eq 16 || x eq 17 || x eq 18 || x eq 19 || x eq 20 || x eq 21 || x eq 22 || x eq 23 || x eq 24 || x eq 25 || x eq 26 || x eq 27 || x eq 28 || x eq 29 || x eq 30 || x eq 31 || x eq 32 || x eq 33 || x eq 34 || x eq 35 || x eq 36 || x eq 37 || x eq 38 || x eq 39 || x eq 40 || x eq 41 || x eq 42 || x eq 43 || x eq 44 || x eq 45 || x eq 46 || x eq 47 || x eq 48 || x eq 49 || x eq 50 || x eq 51 || x eq 52 || x eq 53 || x eq 54 || x eq 55 || x eq 56 || x eq 57 || x eq 58 || x eq 59 || x eq 60 || x eq 61 || x eq -9223372036854775808 || x eq 9223372036854775807 || x eq 62; pub fnc main(): int { return 42; }", "matcher alternatives exceed 64"),
    };
    @TestFactory Stream<DynamicTest> actualSharedSource() {
        assertEquals(11,CASES.length);
        return Stream.of(CASES).map(c->DynamicTest.dynamicTest(c.id(),()->{
            Path p=temp.resolve(c.id()+".atto");
            Files.writeString(p,c.source(),StandardCharsets.UTF_8);
            assertEquals(c.source(),Files.readString(p,StandardCharsets.UTF_8));
            if(c.reject()!=null){
                var error=assertThrows(RuntimeException.class,()->LinkedProgramRunner.validate(p,Map.of()));
                assertNotNull(error.getMessage());
                assertTrue(Pattern.compile(c.reject(),Pattern.CASE_INSENSITIVE).matcher(error.getMessage()).find(),error.getMessage());
            }else{
                var out=new ByteArrayOutputStream();
                var err=new ByteArrayOutputStream();
                var actual=LinkedProgramRunner.runWithExitStatus(p,IsolatePolicy.developer(),ExecutionProfile.serverJit(),out,err);
                assertNotNull(actual.build());
                assertEquals(1,actual.build().units().size());
                assertEquals(42,actual.exitStatus(),c.id());
                assertEquals("",out.toString(StandardCharsets.UTF_8));
            }
        }));
    }
}

package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** A defer runs when its block ends, so nothing in that block may give away what it uses. */
final class DeferKeepsItsObjectsTest {
    private static final String TYPES = """
            define class Box as
              pub let int n;
              pub let mut Array<int> xs;
              constructor(int n) { self.n = n; self.xs = [n]; }
              pub get(): int { return self.n; }
            end
            define class Two as
              pub let Box a;
              pub let Box b;
              constructor() { self.a = new Box(1); self.b = new Box(2); }
            end
            fnc keep(rebind Box b): int { return b.n; }
            fnc look(Box b): int { return b.n; }
            fnc say(int n): void { stdio.println(to_string(n)); return; }
            """;

    /** Each text is the expected result or message, and the program. */
    private static String[] parts(String test) { return test.split(" \\| ", 2); }

    @ParameterizedTest
    @ValueSource(strings = {
        "5 | pub fnc main(): int {\n  val b = new Box(5); if b.n > 1 { defer say(b.n); } return keep(take! b);\n}",
        "1 | pub fnc main(): int {\n  let int t = 0; for (let int i = 0; i < 2; set i <- i + 1) { val b = new Box(i); defer say(b.n); set t <- t + look(b); } return t;\n}",
        "5 | pub fnc main(): int {\n  val b = new Box(5); val int n = b.n; defer say(n); return keep(take! b);\n}",
        "2 | pub fnc main(): int {\n  val t = new Two(); defer say(t.a.n); return keep(take! t.b);\n}",
        "5 | pub fnc main(): int {\n  val b = new Box(5); val c = new Box(6); defer say(c.n); return keep(take! b);\n}",
        "7 | pub fnc main(): int {\n  val b = new Box(5); defer say(b.n); set b.n <- 7; return look(b);\n}",
        "5 | fnc f(): Box { val b = new Box(5); defer say(b.n); return b; }\npub fnc main(): int {\n  return keep(f());\n}"})
    void otherUsesAreFine(String test) {
        String program = TYPES + parts(test)[1];
        OresCompiler.parseAndTypeCheck(program);
        try (Context context = Context.create(OresLanguage.ID)) {
            assertEquals(Integer.parseInt(parts(test)[0]), context.eval(OresLanguage.ID, program).asInt());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "a defer uses it when this block ends | pub fnc main(): int {\n  val b = new Box(5); defer say(b.n); if b.n > 1 { val int a = keep(take! b); } return 1;\n}",
        "a defer uses it when this block ends | pub fnc main(): int {\n  val b = new Box(5); while true { defer say(b.n); val int a = keep(take! b); break; } return 1;\n}",
        "a defer uses it when this block ends | pub fnc main(): int {\n  val t = new Two(); defer say(t.a.n); return keep(take! t.a);\n}",
        "a defer uses it when this block ends | pub fnc main(): int {\n  val t = new Two(); defer say(t.a.n); val u = take! t; return u.b.n;\n}",
        "a defer uses it when this block ends | pub fnc main(): int {\n  val b = new Box(5); if b.n > 1 { defer say(b.n); val int a = keep(take! b); } return 1;\n}",
        "a defer uses it when this block ends | pub fnc main(): int {\n  val b = new Box(5); defer || -> { say(b.n); }; return keep(take! b);\n}",
        "a defer uses it when this block ends | pub fnc main(): int {\n  val b = new Box(5); defer say(look(b)); return keep(take! b);\n}",
        "a defer uses it when this block ends | pub fnc main(): int {\n  val b = new Box(5); defer say(b.get()); return keep(take! b);\n}",
        "a defer uses it when this block ends | fnc g(rebind Box b): int { defer say(b.n); return keep(take! b); }\npub fnc main(): int {\n  return g(new Box(3));\n}",
        "a defer uses it when this block ends | pub fnc main(): int {\n  val b = new Box(5); defer say(b.n); return keep(take! b);\n}",
        "E_BORROW: cannot move 'b' | pub fnc main(): int {\n  val b = new Box(5); val r = borrow! b; defer say(r.n); return keep(take! b);\n}"})
    void theBlockKeepsWhatItsDeferUses(String test) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(TYPES + parts(test)[1])).getMessage();
        assertTrue(message.contains(parts(test)[0]), message);
    }
}

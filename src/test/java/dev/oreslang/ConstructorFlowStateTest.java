package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.ConstructorFlowState;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ConstructorFlowStateTest {
    // Concrete states encode two saturated assignment counts in base three.
    private static final int LIMIT = 1 << 9;
    private static final List<String> FIELDS = List.of("a", "b");
    private static int count(int state, int field) {
        return field == 0 ? state % 3 : state / 3;
    }
    private static ConstructorFlowState concrete(int state) {
        var flow = ConstructorFlowState.blank(FIELDS);
        for (int f = 0; f < 2; f++)
            for (int i = 0; i < count(state, f); i++) flow = flow.write(FIELDS.get(f));
        return flow;
    }
    private static void oracle(int paths, ConstructorFlowState flow) {
        for (int f = 0; f < 2; f++) {
            int min = 2, max = 0;
            for (int s = 0; s < 9; s++) if ((paths & (1 << s)) != 0) {
                min = Math.min(min, count(s, f));
                max = Math.max(max, count(s, f));
            }
            var c = flow.count(FIELDS.get(f));
            assertEquals(min, c.min());
            assertEquals(max, c.max());
            assertEquals(min == 1 && max == 1, c.exactlyOnce());
        }
        boolean complete = true, exact = true;
        for (int s = 0; s < 9; s++) if ((paths & (1 << s)) != 0) {
            complete &= count(s, 0) == 1 && count(s, 1) >= 1;
            exact &= count(s, 0) == 1 && count(s, 1) == 1;
        }
        assertEquals(complete, flow.completeWithFixedFields(Set.of("a")));
        assertEquals(exact, flow.completeExactlyOnce());
    }
    @Test void exhaustiveTwoFieldIntervalsAgreeWithConcretePaths() {
        var states = new ConstructorFlowState[LIMIT];
        for (int paths = 1; paths < LIMIT; paths++) {
            ConstructorFlowState result = null;
            for (int s = 0; s < 9; s++) if ((paths & (1 << s)) != 0)
                result = result == null ? concrete(s) : result.join(concrete(s));
            states[paths] = result;
            oracle(paths, result);
            for (int f = 0; f < 2; f++) {
                int updated = 0;
                for (int s = 0; s < 9; s++) if ((paths & (1 << s)) != 0) {
                    int next = count(s, f) == 2 ? s : s + (f == 0 ? 1 : 3);
                    updated |= 1 << next;
                }
                oracle(updated, result.write(FIELDS.get(f)));
            }
        }
        int joins = 0;
        for (int a = 1; a < LIMIT; a++) for (int b = 1; b < LIMIT; b++) {
            assertEquals(states[a | b], states[a].join(states[b]));
            joins++;
        }
        assertEquals(261121, joins);
        System.out.println("CONSTRUCTOR_FLOW_ORACLE_PASS path_sets=511 joins="+joins+" writes=1022");
    }

    private static Ast.Program source(String body) {
        return Parser.parse("""
            define class Counter as
                val int a;
                val int b;
                constructor(bool flag) {
                    %s
                }
            end
            """.formatted(body));
    }
    @Test void directAndBranchCompleteConstructorsPassBothCheckers() {
        for (String body : List.of(
                "self.a = 20; self.b = self.a + 22;",
                "if flag then self.a = 20; else self.a = 21; fi self.b = self.a + 22;",
                "if flag then self.a = 20; self.b = 22; return; else self.a = 21; self.b = 21; fi")) {
            Ast.Program p = source(body);
            assertDoesNotThrow(() -> TypeChecker.checkTypes(p), body);
            assertDoesNotThrow(() -> OwnershipChecker.check(p), body);
        }
    }
    @Test void valueMatchPrefixCannotReadBeforeFieldInitialization() {
        Ast.Program invalid = source("""
            self.b = match<int> flag over
                on true -> ::
                    val int before = self.a;
                    return before;
                end
                on false -> 22;
            end;
            self.a = 20;
            """);
        Ast.ClassDecl klass = (Ast.ClassDecl) invalid.modules().getFirst().declarations().getFirst();
        var direct = assertThrows(IllegalArgumentException.class,
                () -> dev.oreslang.types.ConstructorValInitialization.check(klass));
        assertTrue(direct.getMessage().contains("read before constructor initialization"), direct.getMessage());
        var type = assertThrows(IllegalArgumentException.class, () -> TypeChecker.checkTypes(invalid));
        var ownership = assertThrows(IllegalArgumentException.class, () -> OwnershipChecker.check(invalid));
        assertTrue(type.getMessage().contains("read before constructor initialization"), type.getMessage());
        assertTrue(ownership.getMessage().contains("read before constructor initialization"), ownership.getMessage());
        Ast.Program valid = source("""
            self.a = 20;
            self.b = match<int> flag over
                on true -> ::
                    val int after = self.a;
                    return after + 2;
                end
                on false -> 22;
            end;
            """);
        assertDoesNotThrow(() -> TypeChecker.checkTypes(valid));
        assertDoesNotThrow(() -> OwnershipChecker.check(valid));
    }

    @Test void valueWrappersDoNotHideReadsAndAllowInitializedValues() {
        // Direct proof tests use parsed source even for named calls whose
        // independent callable admission gate may still reject the syntax.
        for (String expression : List.of(
                "consume(value: self.a)",
                "Map.of<int,int>(self.a => 22)",
                "Map.of<int,int>(22 => self.a)",
                "self.a.member")) {
            Ast.Program invalid = source("val value = " + expression + "; self.a = 20; self.b = 22;");
            Ast.ClassDecl broken = (Ast.ClassDecl) invalid.modules().getFirst().declarations().getFirst();
            var error = assertThrows(IllegalArgumentException.class,
                    () -> dev.oreslang.types.ConstructorValInitialization.check(broken));
            assertTrue(error.getMessage().contains("read before constructor initialization"), error.getMessage());
            Ast.Program valid = source("self.a = 20; val value = " + expression + "; self.b = 22;");
            Ast.ClassDecl complete = (Ast.ClassDecl) valid.modules().getFirst().declarations().getFirst();
            assertDoesNotThrow(() -> dev.oreslang.types.ConstructorValInitialization.check(complete), expression);
        }
    }

    @Test void countedLoopInitializerExecutesOnceEvenWhenBodyDoesNotRun() {
        Ast.Program valid = source("for (self.a = 20; false;) {} self.b = self.a + 2;");
        assertDoesNotThrow(() -> TypeChecker.checkTypes(valid));
        assertDoesNotThrow(() -> OwnershipChecker.check(valid));
        for (String body : List.of(
                "for (self.a = 20; false;) {} self.a = 21; self.b = 22;",
                "for (self.a = 20; false; self.b = 22) {} self.b = 22;",
                "for (self.a = self.b; false;) {} self.b = 22;")) {
            Ast.Program invalid = source(body);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.checkTypes(invalid), body);
            assertThrows(IllegalArgumentException.class, () -> OwnershipChecker.check(invalid), body);
        }
    }

    @Test void abruptConstructorPathsDoNotRequireSuccessfulInitialization() {
        for (String effect : List.of("throw", "raise", "panic")) {
            String template = """
                define class Box as
                    val int a;
                    val int b;
                    constructor(bool flag, Error payload) {
                        %s
                    }
                end
                """;
            for (String body : List.of(effect + " payload;",
                    "if flag then " + effect + " payload; else self.a = 20; fi self.b = 22;")) {
                Ast.Program p = Parser.parse(template.formatted(body));
                assertDoesNotThrow(() -> TypeChecker.checkTypes(p), body);
                assertDoesNotThrow(() -> OwnershipChecker.check(p), body);
            }
            Ast.Program incomplete = Parser.parse(template.formatted(
                    "if flag then " + effect + " payload; fi self.b = 22;"));
            var failure = assertThrows(IllegalArgumentException.class, () -> TypeChecker.checkTypes(incomplete));
            assertTrue(failure.getMessage().contains("did not initialize field 'a'"), failure.getMessage());
            assertThrows(IllegalArgumentException.class, () -> OwnershipChecker.check(incomplete));
        }
    }

    private static String writes(int mask) {
        return ((mask & 1) != 0 ? "self.a = 20;" : "")
                + ((mask & 2) != 0 ? "self.b = 22;" : "");
    }
    private static String exit(int mode) {
        return switch (mode) {
            case 0 -> "";
            case 1 -> "throw payload;";
            case 2 -> "return;";
            default -> throw new AssertionError(mode);
        };
    }
    // Independent concrete branch oracle: aborted paths do not publish;
    // returned paths must already be complete; normal paths execute the tail.
    private static boolean acceptsPath(int mask, int mode, int tail) {
        if (mode == 1) return true;
        if (mode == 2) return mask == 3;
        return (mask & tail) == 0 && (mask | tail) == 3;
    }
    @Test void exhaustiveAbruptAndNormalBranchPathsAgreeWithConcreteOracle() {
        int checked = 0, accepted = 0;
        for (int a = 0; a < 4; a++) for (int am = 0; am < 3; am++)
        for (int b = 0; b < 4; b++) for (int bm = 0; bm < 3; bm++)
        for (int tail = 0; tail < 4; tail++) {
            String body = "if flag then " + writes(a) + exit(am)
                    + " else " + writes(b) + exit(bm) + " fi " + writes(tail);
            Ast.Program p = Parser.parse("""
                define class Box as
                    val int a;
                    val int b;
                    constructor(bool flag, Error payload) { %s }
                end
                """.formatted(body));
            Ast.ClassDecl klass = (Ast.ClassDecl) p.modules().getFirst().declarations().stream()
                    .filter(d -> d instanceof Ast.ClassDecl c && c.name().equals("Box")).findFirst().orElseThrow();
            boolean valid = acceptsPath(a, am, tail) && acceptsPath(b, bm, tail);
            if (valid) {
                assertDoesNotThrow(() -> dev.oreslang.types.ConstructorValInitialization.check(klass), body);
                accepted++;
            } else {
                assertThrows(IllegalArgumentException.class,
                        () -> dev.oreslang.types.ConstructorValInitialization.check(klass), body);
            }
            checked++;
        }
        assertEquals(576, checked);
        assertEquals(144, accepted);
        System.out.println("JAVA_CONSTRUCTOR_ABRUPT_ORACLE_PASS paths="+checked+" accepted="+accepted);
    }

    @Test void missingFieldsAndReadsAreStaticErrorsInBothCheckers() {
        String[][] cases = {
            {"self.a = 1;", "did not initialize field 'b'"},
            {"if flag then self.a = 1; fi self.b = 2;", "did not initialize field 'a'"},
            {"if flag then return; fi self.a = 1; self.b = 2;", "did not initialize field 'a'"},
            {"self.b = self.a; self.a = 1;", "read before constructor initialization"},
            {"if flag then self.a = 1; fi self.b = self.a;", "read before constructor initialization"},
            {"loop { return; } self.a = 1; self.b = 2;", "did not initialize field 'a'"}
        };
        for (String[] row : cases) {
            Ast.Program p = source(row[0]);
            var t = assertThrows(IllegalArgumentException.class, () -> TypeChecker.checkTypes(p), row[0]);
            var o = assertThrows(IllegalArgumentException.class, () -> OwnershipChecker.check(p), row[0]);
            assertTrue(t.getMessage().contains(row[1]), t.getMessage());
            assertTrue(o.getMessage().contains(row[1]), o.getMessage());
        }
    }
    @Test void compositionOracleAgreesWithConcreteEffects() {
        ConstructorFlowCompositionOracle.verify();
    }
}

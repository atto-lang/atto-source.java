package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** A value conditional has no effect, in any arm or predicate (atto-spec, chapter 27). */
final class ValueConditionalEffectsTest {
    private static final String HELPERS = """
            fnc show(int n): int { stdio.println(n); return n; }
            fnc via(int n): int { return show(n) + 1; }
            fnc plus(int n): int { return n + 1; }
            fnc total(int n): int {
                let mut int sum = 0;
                for (let mut int i = 0; i < n; set i <- i + 1) { set sum <- sum + i; }
                return sum;
            }
            define interface Shape as
                area(): int;
            end
            define class Loud implements Shape as
                pub let int n;
                constructor(int n) { self.n = n; stdio.println(n); }
                pub area(self): int { stdio.println(self.n); return self.n; }
            end
            define class Quiet as
                pub let int n;
                constructor(int n) { self.n = n; }
                pub area(self): int { return self.n; }
            end
            fnc size(Shape s): int { return s.area(); }
            """;

    private static void check(String body) {
        OresCompiler.parseAndTypeCheck(HELPERS + "pub fnc main(): int { " + body + " }");
    }

    private static void refused(String body, String effect) {
        var error = assertThrows(IllegalArgumentException.class, () -> check(body), body);
        assertTrue(error.getMessage().contains("E_IF_EFFECT: value conditional in main includes " + effect),
                error::getMessage);
    }

    @Test void refusesAnEffectInEveryPart() {
        refused("return true ? 42 : show(1);", "stdio output through show;");
        refused("return true ? show(1) : 42;", "stdio output through show;");
        refused("return show(1) > 0 ? 1 : 2;", "stdio output through show;");
        refused("return if true then 1 else show(2) fi;", "stdio output through show;");
        refused("return if show(1) > 0 then 1 else 2 fi;", "stdio output through show;");
        refused("return if false then 1 elif show(1) > 0 then 2 else 3 fi;", "stdio output through show;");
        refused("return true ? 1 : false ? 2 : show(3);", "stdio output through show;");
    }

    @Test void namesTheCallsThatLeadToTheEffect() {
        refused("return true ? 42 : plus(via(1));", "stdio output through via -> show;");
    }

    @Test void followsMethodsConstructorsAndImplementations() {
        refused("val Loud l = new Loud(1); return true ? 42 : l.area();", "stdio output through area;");
        refused("val Loud l = new Loud(1); return true ? 42 : size(l);", "stdio output through size -> area;");
        refused("val Loud l = true ? new Loud(1) : new Loud(2); return l.n;", "stdio output through a constructor;");
    }

    @Test void refusesAnAssignmentInAnArm() {
        refused("let mut int x = 1; val int y = true ? 42 : (x += 2); return y;", "assignment;");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "return true ? plus(41) : total(4);",
            "val Quiet q = true ? new Quiet(1) : new Quiet(2); return true ? q.n : q.area();",
            "val int z = show(1); return z > 0 ? z : 0;",
            "if true do show(1); else show(2); fi return 0;",
            "if show(1) > 0 do return 1; fi return show(0);"})
    void acceptsPureArmsAndEffectsElsewhere(String body) {
        assertDoesNotThrow(() -> check(body));
    }
}

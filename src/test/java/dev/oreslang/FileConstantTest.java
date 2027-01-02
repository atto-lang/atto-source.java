package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** {@code define const int limit = 5;} in one file (atto-spec file-module-const-v1). */
class FileConstantTest {
    private static final String END = " pub fnc main(): int { return 1; }";

    private static void check(String source) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
    }

    private static void gives(long expected, String source) throws Exception {
        check(source);
        try (Context context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
            assertEquals(expected, context.eval(Source.newBuilder("ores", source, "c.atto").build()).asLong(), source);
        }
    }

    private static void refused(String code, String source) {
        String message = String.valueOf(
                assertThrows(IllegalArgumentException.class, () -> check(source), source).getMessage());
        assertTrue(message.contains(code), code + " expected for " + source + "\n" + message);
    }

    /** The value of {@code expression} as a constant, and as the same expression in a function. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "int; 1 <<< 2 | 1; 5", "int; -5; -5", "int; ~0; -1", "int; 1 <<< 10 ^^ 3; 1027", "int; 1027 >>> 1 & 511; 1",
        "int; -8 ashr 1; -4", "int; 2 + 3 * 4 - 1; 13", "int; if 3 > 2 then 7 else 8 fi; 7",
        "bool; 3 < 4 && !(1 == 2); 1", "bool; not (1 neq 1) and 2 >= 2; 1",
        "double; 1 / 2; 0.5", "double; 2.0 * 1.5 - 1.0; 2.0", "double; -0.5; -0.5"})
    void aConstantHasTheValueOfTheSameExpression(String type, String expression, String expected) throws Exception {
        String same = type.equals("bool") ? "seen" : "seen == " + expected;
        for (String separator : new String[] {"=", "as"}) {
            gives(1, "define const " + type + " seen " + separator + " " + expression + ";"
                    + " pub fnc main(): int { val " + type + " same = " + expression + ";"
                    + " if " + same + " && seen == same { return 1; } return 0; }");
        }
    }

    @Test void theOrderOfDeclarationsDoesNotMatter() throws Exception {
        gives(2, "pub fnc main(): int { return b; } define const int b = a + 1; define const int a = 1;");
        gives(3, "define const String a = \"ab\"; define const string b as a + \"c\";"
                + " pub fnc main(): int { return b.length; }");
        gives(4, "type Count = int; define const Count n = 4; pub fnc main(): int { return n; }");
        gives(6, "define pub const int a = 1; pub define const int b = 2; internal define const int c = 3;"
                + " pub fnc main(): int { return a + b + c; }");
    }

    @Test void everySpellingIsTheSameDeclaration() throws Exception {
        for (String declared : new String[] {"limit: int = 5", "limit: int as 5", "limit = 5", "limit as 2 + 3"}) {
            gives(5, "define const " + declared + "; pub fnc main(): int { return limit; }");
        }
    }

    /** This compiler does not have these yet in a function. */
    @Test void aConstantMayMixNumbersAndUseExclusiveOr() throws Exception {
        gives(1, "define const bool one = true ^^ false; pub fnc main(): int { if one { return 1; } return 0; }");
        gives(1, "define const double two = 2 * 1.5 - 1; pub fnc main(): int { if two == 2.0 { return 1; } return 0; }");
    }

    @Test void onlyThePartThatRunsCanOverflow() throws Exception {
        String most = "define const int most = 9223372036854775807; define const int a = ";
        String end = "; pub fnc main(): int { return a; }";
        gives(1, most + "if true then 1 else most + 1 fi" + end);
        gives(2, most + "if most < 0 && most + 1 > 0 then 1 else 2 fi" + end);
        gives(1, most + "if most > 0 || most + 1 > 0 then 1 else 2 fi" + end);
        refused("E_CONST_OVERFLOW", most + "if false then 1 else most + 1 fi" + end);
        refused("E_CONST_OVERFLOW", most + "-(-most - 1)" + end);
        refused("E_CONST_TYPE", most + "if true then 1 else \"x\" fi" + end);
        refused("E_CONST_TYPE", most + "if false && 1 then 1 else 2 fi" + end);
    }

    @Test void aConstantWorksWhereverALiteralDoes() throws Exception {
        gives(3, "define const int n = 3; define class Box as pub val int a = n; end"
                + " pub fnc main(): int { val Box b = new Box(); return b.a; }");
        gives(6, "define const int n = 3; fnc same<T>(T x): T { return x; } fnc more<T>(T x): int { return n; }"
                + " pub fnc main(): int { return same<int>(n) + more<bool>(true); }");
        gives(9, "define const int n = 3; pub fnc main(): int { let int sum = 0;"
                + " for (let int i = 0; i < n; i++) { set sum <- sum + n; } return sum; }");
        gives(4, "define const int n = 3; define class Box as val int a = 1; pub more(): int { return self.a + n; } end"
                + " pub fnc main(): int { val Box b = new Box(); return b.more(); }");
        gives(8, "define const int n = 3; pub fnc main(): int { val add = |int x| -> x + n; return add(5); }");
        gives(3, "define const int n = 3; pub fnc main(): int { val xs = [1, n]; return xs[1]; }");
    }

    @Test void aNearerNameHidesTheConstant() throws Exception {
        gives(53, "define const int n = 3; fnc id(int n): int { return n; }"
                + " pub fnc main(): int { return id(5) * 10 + n; }");
        gives(43, "define const int n = 3; pub fnc main(): int {"
                + " val int before = n; val int n = before + 1; return n * 10 + before; }");
        gives(73, "define const int n = 3; pub fnc main(): int { let int sum = 0;"
                + " if sum == 0 { val int n = 7; set sum <- n; } return sum * 10 + n; }");
        gives(23, "define const int i = 3; pub fnc main(): int { let int sum = 0;"
                + " for (let int i = 0; i < 2; i++) { set sum <- sum + 1; } return sum * 10 + i; }");
        gives(43, "define const int v = 3; define enum E { A { v: int }, B } pub fnc main(): int {"
                + " val E e = E.A { v: 4 }; val int r = match e over on A { v } -> v, on B -> v end; return r * 10 + v; }");
        gives(33, "define const int x = 3; pub fnc main(): int { let int sum = 0;"
                + " for val x of [1, 2] { set sum <- sum + x; } return sum * 10 + x; }");
        gives(53, "define const int x = 3; pub fnc main(): int { val same = |int x| -> x; return same(5) * 10 + x; }");
        // This compiler wants self for a field, so the bare name is refused; it is not the constant.
        String box = "define const int a = 3; define class Box as val int a = 7; pub get(): int { return %s; } end"
                + " pub fnc main(): int { val Box b = new Box(); return b.get() * 10 + a; }";
        gives(73, box.formatted("self.a"));
        refused("unknown name 'a'", box.formatted("a"));
    }

    @Test void aModuleHasItsOwnConstants() throws Exception {
        String module = "define module Limits as define pub const int most = low * 10; define const int low = 2;"
                + " pub fnc least(): int { return low; } end ";
        gives(22, module + "pub fnc main(): int { return Limits.most + Limits.least(); }");
        refused("E_PRIVATE", module + "pub fnc main(): int { return Limits.low; }");
        refused("low", module + "pub fnc main(): int { return low; }");
        gives(25, module + "define const int low = 5; pub fnc main(): int { return Limits.most + low; }");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "E_CONST_CYCLE | int a = a;", "E_CONST_CYCLE | int a = b; define const int b = a + 1;",
        "E_CONST_OVERFLOW | int a = 9223372036854775807 + 1;", "E_CONST_OVERFLOW | int a = 1 <<< 64;",
        "E_CONST_TYPE | int a = \"x\";", "E_CONST_TYPE | int a = 1 / 2;", "E_CONST_TYPE | String a = 1 + \"x\";",
        "E_CONST | Array<int> a = [1];", "E_CONST | int a = f(); fnc f(): int { return 1; }",
        "E_UNBOUND | int a = missing;", "E_DUPLICATE | int a = 1; define const int a = 2;",
        "E_DUPLICATE | int a = 1; fnc a(): int { return 2; }",
        "E_DUPLICATE | int A = 1; define class A as val int x = 1; end", "E_GLOBAL_MUTABLE | mut int a = 1;",
        "expected | int a;",
        "E_CONST | String a = std.env.other(\"A\");", "E_CONST: read_env takes | String a = std.env.read_env();",
        "E_CONST_TYPE | String a = std.env.read_env(7);", "E_CONST_TYPE | int a = std.env.read_env(\"PORT\");",
        "E_CONST: read_env can only be | String a = \"x\" + os.read_env(\"A\");",
        "E_CONST: a has its value when | String a = os.read_env(\"A\"); define const String b = a + \"x\";",
        "E_CONST | String a = os.read_env(\"A\"); define module os as pub fnc read_env(String n): String { return n; } end"})
    void aWrongConstantIsRefused(String code, String declared) {
        refused(code, "define const " + declared + END);
    }

    @Test void aConstantIsNoPlace() {
        String one = "define const int a = 1; ";
        refused("E_ASSIGN_CONST", one + "pub fnc main(): int { set a <- 2; return a; }");
        refused("E_ASSIGN_CONST", one + "pub fnc main(): int { set a <- a + 2; return a; }");
        refused("is not a function", one + "pub fnc main(): int { return a(); }");
        refused("cannot be used on it", one + "fnc f(mut int x): void { }"
                + " pub fnc main(): int { f(borrow! mut a); return a; }");
        refused("cannot be used on it", one + "pub fnc main(): int { val b = take! a; return b; }");
    }
}

package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/** Accept and refuse pairs for compiler rules that once disagreed with each other. */
final class CompilerSoundnessRegressionTest {
    private static final String BOX = """
            define class Box as
              pub int n = 4;
            end
            """;

    private static void accepted(String source) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
    }

    private static void refused(String source, String reason) {
        var failure = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(failure.getMessage().contains(reason), failure::getMessage);
    }

    private static String run(String source) throws Exception {
        var output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(output).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, source, "regression.ores").build());
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void blockingSelectReturnsOnlyWhenEveryArmReturns() {
        accepted("""
                suspends fnc f(Channel<int> c): int {
                  do select first { when readch c: const v { return v; } }
                }
                """);
        refused("""
                suspends fnc f(Channel<int> c): int {
                  do select first { when readch c: const v { stdio.println(v); } }
                }
                """, "must explicitly return on every path");
    }

    @Test
    void breakInsideSelectLeavesTheEnclosingLoop() {
        refused("""
                suspends fnc f(Channel<int> c): int {
                  while true { do select first { when readch c: const v { break; } } }
                }
                """, "must explicitly return on every path");
    }

    @Test
    void explicitLoanReachesReadingFormalButNotConsumingFormal() throws Exception {
        assertEquals("4", run(BOX + """
                fnc peek(Box b): int { return b.n; }
                pub fnc main(): void {
                  val Box b = new Box();
                  stdio.stdout.write(peek(rt borrow b));
                  return;
                }
                """));
        refused(BOX + """
                fnc eat(Box b): Box { return take! b; }
                fnc f(): void { val Box b = new Box(); eat(rt borrow b); return; }
                """, "E_BORROW");
    }

    @Test
    void aliasOfSelfKeepsTheReceiverLoan() throws Exception {
        String box = """
                define class Box as
                  pub int n = 4;
                  pub me(): self { val a = self; return a; }
                end
                """;
        assertEquals("4", run(box + """
                pub fnc main(): void {
                  val Box b = new Box();
                  stdio.stdout.write(b.me().n);
                  return;
                }
                """));
        refused("""
                define class Box as
                  pub bad(): Box { val a = self; return rt take a; }
                end
                """, "E_BORROW");
        refused("""
                define class Box as
                  pub int n = 4;
                  pub suspends bad(Channel<int> c): int { val a = self; val int v = readch c; return a.n + v; }
                end
                """, "E_LOAN_SUSPEND");
    }

    @Test
    void tupleSpellingsKeepGroupingSeparate() {
        accepted("fnc f(): void { val a = (); val b = (1,); val int c = (1); return; }");
        refused("fnc f(): void { val b = (1,,); return; }", "expected expression");
    }

    @Test
    void onlyAClosedCallLetsALambdaOmitItsSemicolon() {
        String twice = """
                define class S as
                  pub twice(Fnc<int, int> g): int { return g(1) + g(2); }
                end
                """;
        accepted(twice + "fnc f(): int { val S s = new S(); return s.twice((int x) -> x + 1) }");
        refused("fnc f(): void { val g = (int x) -> x + 1 return; }", "require an explicit ';'");
    }

    @Test
    void mapWritesNeedAWritableOwner() {
        accepted("fnc f(): int { val m = Map.of<String, int>(); m[\"a\"] = 1; return 1; }");
        refused("fnc f(Map<String, int> m): int { m[\"a\"] = 1; return 1; }", "writable");
    }

    @Test
    void fixedArraySpreadSuppliesItsStaticWidth() throws Exception {
        assertEquals("7", run("""
                fnc add(int a, int b): int { return a + b; }
                fnc total(FixedArray[2 of int] xs): int { return add(...xs); }
                pub fnc main(): void { stdio.stdout.write(total([3, 4])); return; }
                """));
    }

    @Test
    void remainderByZeroIsACatchableGuestError() throws Exception {
        for (String operation : new String[] {"rem", "mod"}) {
            assertEquals("caught", run("""
                    fnc apply(int a, int b): int { return Integer.%s(a, b); }
                    pub fnc main(): void {
                      try { stdio.stdout.write(apply(1, 0)); } catch (err) { stdio.stdout.write("caught"); }
                      return;
                    }
                    """.formatted(operation)));
        }
    }

    @Test
    void recursiveGenericClassesPropagateTheChannelPayloadRule() {
        String types = """
                define class Left<T> as
                  pub let Option<Right<T>> right;
                end
                define class Right<U> as
                  pub let Option<Left<U>> left;
                  pub val Channel<U> values;
                end
                """;
        accepted(types + "fnc f(Left<int> value): void { return; }");
        refused(types + "fnc f(Left<Fnc<int, int>> value): void { return; }", "cannot transport functions");
    }

    @Test
    void recursiveGenericFunctionsPropagateTheChannelPayloadRule() {
        String functions = """
                fnc even<T>(T value, int n): void { if n > 0; then odd(take! value, n - 1); fi return; }
                fnc odd<U>(U value, int n): void {
                  val Channel<U> values = Channel.new<U>(1);
                  even(take! value, n);
                  return;
                }
                """;
        accepted(functions + "fnc f(): void { even(1, 2); return; }");
        refused(functions + "fnc f(Fnc<int, int> g): void { even(take! g, 2); return; }",
                "cannot transport functions");
    }

    @Test
    void sameGenericNameInAnotherDeclarationIsNotConfused() {
        accepted("""
                fnc make<T>(T value): Channel<T> { return Channel.new<T>(1); }
                fnc keep<T>(T value): void { val made = make(1); return; }
                fnc f(rebind Fnc<int, int> g): void { keep(take! g); return; }
                """);
    }
}

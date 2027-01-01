package dev.oreslang;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * A constructor and a field initializer cannot suspend. A function with a loop
 * gives them its value, although it runs as a task when other code calls it.
 */
@Timeout(20)
final class ConstructorLoopCallTest {
    private static final String COMMON = """
            fnc count(int n): int {
              let mut int k = 0;
              for (let int i = 0; i < n; set i <- i + 1) { set k <- k + 1; }
              return k;
            }
            fnc deep(int n): int { if n < 1; do return 0; fi return 1 + deep(n - 1); }
            fnc fill(mut Array<int> b, int n): void {
              for (let int i = 0; i < n; set i <- i + 1) { b.add(i); }
              return;
            }
            fnc checked(int n): int {
              let mut int k = 0;
              while (k < n) { set k <- k + 1; }
              if k > 1; do throw new Error("boom"); fi
              return k;
            }
            fnc out(int v): void { stdio.stdout.write(v.to_string() + " "); return; }
            """;

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void aConstructorGetsTheValue(String name, String expected, String constructorBody) throws Exception {
        String type = """
                define class P as
                  pub let int a;
                  constructor(int n) {
                %s
                  }
                end
                """.formatted(constructorBody);
        String use = "val P p = new P(3); out(p.a);";
        assertEquals(expected, run(type, "pub fnc main(): int { " + use + " return 0; }"), "from a plain function");
        assertEquals(expected, run(type, "pub suspends routine main(): void { val Future<int> t = task { "
                + use + " return 0; }; val int result = await t; return; }"), "from a task");
    }

    static List<Arguments> aConstructorGetsTheValue() {
        return List.of(
                arguments("field", "3", "self.a = count(n);"),
                arguments("operand", "4", "self.a = count(n) + 1;"),
                arguments("local", "3", "val int x = count(n); self.a = x;"),
                arguments("condition", "1", "if count(n) == 3; do self.a = 1; else self.a = 2; fi"),
                arguments("array element", "3",
                        "let mut Array<int> b = new Array<int>(); b.add(count(n)); self.a = b.get(0);"),
                arguments("array filled in a loop", "7", """
                        let mut Array<int> b = new Array<int>();
                        for (let int i = 0; i < n; set i <- i + 1) { b.add(count(i + 5)); }
                        self.a = b.get(2);
                        """),
                arguments("void callee", "3",
                        "let mut Array<int> b = new Array<int>(); fill(borrow! b, n); self.a = b.size;"),
                arguments("nested calls", "6", "self.a = count(count(n) + count(n));"),
                arguments("recursion", "1000", "self.a = deep(n + 997);"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void otherPlacesThatCannotSuspend(String name, String expected, String declarations, String body) throws Exception {
        assertEquals(expected, run(declarations, "pub fnc main(): int { " + body + " return 0; }"));
    }

    static List<Arguments> otherPlacesThatCannotSuspend() {
        return List.of(
                arguments("error thrown by the callee", "99", """
                        define class P as
                          pub let int a;
                          constructor(int n) { self.a = checked(n); }
                        end
                        """, "try { val P p = new P(3); out(p.a); } catch (e) { out(99); }"),
                arguments("a constructor in a constructor", "4", """
                        define class Q as
                          pub let int a;
                          constructor(int n) { self.a = count(n); }
                        end
                        define class P as
                          pub let int a;
                          constructor(int n) { val Q q = new Q(n); self.a = q.a + 1; }
                        end
                        """, "val P p = new P(3); out(p.a);"),
                arguments("a method of an argument", "4", """
                        define class M as
                          let int k;
                          constructor(int n) { self.k = n; }
                          pub size(): int { return count(self.k); }
                          pub loops(): int {
                            let mut int s = 0;
                            for (let int i = 0; i < self.k; set i <- i + 1) { set s <- s + 1; }
                            return s;
                          }
                        end
                        define class P as
                          pub let int a;
                          constructor(M m) { if m.size() == 4; do self.a = m.loops(); else self.a = 0; fi }
                        end
                        """, "val M m = new M(4); val P p = new P(take! m); out(p.a);"),
                arguments("a static function", "6", """
                        define class M as
                          pub static fnc twice(int n): int {
                            let mut int k = 0;
                            for (let int i = 0; i < n; set i <- i + 1) { set k <- k + 2; }
                            return k;
                          }
                        end
                        define class P as
                          pub let int a;
                          constructor(int n) { self.a = M.twice(n); }
                        end
                        """, "val P p = new P(3); out(p.a);"),
                arguments("a module value", "6", """
                        define module m as
                          pub val int k = count(5);
                        end
                        """, "out(m.k + 1);"),
                arguments("ordinary calls afterwards", "3 5", """
                        define class P as
                          pub let int a;
                          constructor(int n) { self.a = count(n); }
                        end
                        """, "val P p = new P(3); out(p.a); out(count(5));"));
    }

    private static String run(String declarations, String main) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, COMMON + declarations + main, "constructor-loop-call.atto")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8).trim();
    }
}

package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parameters that may receive ownership are marked `mut` or `rebind`, and only the
 * caller writes `take!` (atto-spec decision "ownership operators, call site only").
 */
final class OwnershipParametersTest {
    @TempDir
    Path temp;

    private static final String PARCEL = "define class P as\n  pub let int v = 42;\nend\n";
    private static final String KEEPER = """
            define class H as
              let P p;
              constructor(rebind P q) { set self.p <- take! q; }
              pub fnc get(): int { return self.p.v; }
            end
            """;
    private static final String READER = """
            define class R as
              let int n;
              constructor(rebind P q) { set self.n <- q.v; }
              pub fnc get(): int { return self.n; }
            end
            """;
    private static final String CONTRACT = """
            define interface K as
              fnc keep(rebind P p): int;
            end
            define class Q implements K as
              pub fnc keep(rebind P p): int { return p.v; }
            end
            """;

    private static String program(String declarations, String body) {
        String prelude = switch (declarations.length() > 1 ? "" : declarations) {
            case "H" -> KEEPER;
            case "R" -> READER;
            case "K" -> CONTRACT;
            default -> declarations;
        };
        return PARCEL + prelude + "\nfnc answer(): int { " + body + " }\n"
                + "pub fnc main(): void { stdio.stdout.write(answer()); return; }\n";
    }

    @Test
    void rebindDoesNotTurnAnExplicitBorrowIntoAnOwner() {
        for (String access : new String[]{"borrow", "borrow mut"}) {
            var program = Parser.parse(PARCEL + """
                    susp fnc later(rebind %s P p): int { await process.sleep_async(5); return p.v; }
                    pub susp fnc main(): int {
                      let mut P a = new P();
                      return later(take! a);
                    }
                    """.formatted(access));
            var later = program.modules().getFirst().declarations().stream()
                    .filter(Ast.FunctionDecl.class::isInstance).map(Ast.FunctionDecl.class::cast)
                    .filter(f -> f.name().equals("later")).findFirst().orElseThrow();
            var item = later.parameters().getFirst();
            assertEquals(Ast.Param.Receives.REBIND, item.receives());
            assertTrue(item.type().isBorrow());
            assertEquals(access.equals("borrow mut"), item.type().mutableBorrow());
            var failure = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(program));
            assertTrue(failure.getMessage().contains("borrow"), failure::getMessage);
        }
    }

    @Test
    void suspendingWriterOwnsItsArgumentUntilResumed() throws Exception {
        String source = PARCEL + """
                susp fnc later(mut P p): int {
                  await process.sleep_async(5);
                  set p.v <- p.v + 1;
                  return p.v;
                }
                pub susp fnc main(): void {
                  let mut P a = new P();
                  val n = later(take! a);
                  stdio.stdout.write(n);
                  return;
                }
                """;
        assertEquals("43", run(source));
        var loan = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source.replace("take! a", "borrow! a"))));
        assertTrue(loan.getMessage().contains("E_OWNERSHIP"), loan::getMessage);
        var reuse = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source.replace("write(n)", "write(a.v)"))));
        assertTrue(reuse.getMessage().contains("E_MOVED"), reuse::getMessage);
    }

    @Test
    void taskKeepsTransferredArgumentAfterCreatorReturns() throws Exception {
        String source = PARCEL + """
                susp fnc later(rebind P p): int { await process.sleep_async(5); return p.v; }
                fnc start(): Future<int> {
                  let mut P a = new P();
                  val Future<int> result = task<int> { return later(take! a); };
                  return result;
                }
                pub susp fnc main(): void {
                  val answer = await start();
                  stdio.stdout.write(answer);
                  return;
                }
                """;
        assertEquals("42", run(source));
        var reuse = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(
                source.replace("return result;", "val stale = a.v; return result;"))));
        assertTrue(reuse.getMessage().contains("E_MOVED"), reuse::getMessage);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            // The body keeps the value: the caller gives it up.
            "fnc f(rebind P p): P { return p; }                      | val a = new P(); val q = f(take! a); return q.v;",
            "fnc f(rebind P p): P { return take! p; }                | val a = new P(); val q = f(take! a); return q.v;",
            "fnc f(mut P p): P { set p.v <- 42; return p; }          | val a = new P(); val q = f(take! a); return q.v;",
            "fnc f(rebind mut P p): P { set p.v <- 42; return p; }   | val a = new P(); val q = f(take! a); return q.v;",
            "fnc f(rebind p: P): P { return p; }                     | val a = new P(); val q = f(take! a); return q.v;",
            "fnc f<T>(rebind T p): T { return p; }                   | val a = new P(); val q = f(take! a); return q.v;",
            "fnc f(rebind P p): P { return p; }                      | val q = f(new P()); return q.v;",
            // The body only uses it: the caller may lend it or give it up.
            "fnc f(rebind P p): int { return p.v; }                  | val a = new P(); return f(a) + f(borrow! a) - a.v;",
            "fnc f(rebind P p): int { return p.v; }                  | val a = new P(); return f(take! a);",
            "fnc f(mut P p): void { set p.v <- 7; }                  | val a = new P(); f(borrow! a); return a.v + 35;",
            "fnc f(p: mut P): void { set p.v <- 7; }                 | val a = new P(); f(borrow! a); return a.v + 35;",
            "fnc f(mut P p): int { set p.v <- 41; return p.v + 1; }  | val a = new P(); return f(take! a);",
            "susp fnc f(rebind P p): int { return p.v; } fnc g(): int { return 42; } | return g();",
            "R                                                       | val a = new P(); val r = new R(a); return r.get() + a.v - 42;",
            "H                                                       | val a = new P(); val h = new H(take! a); return h.get();",
            "K                                                       | val a = new P(); val K k = new Q(); return k.keep(take! a);",
            // Built-in values are copied, so `rebind` only makes the name assignable.
            "fnc f(rebind int n): int { set n <- n + 1; return n; }  | return f(41);",
            // `rebind` stays an ordinary name elsewhere.
            "fnc f(int rebind): int { return rebind; }               | return f(42);",
    })
    void accepts(String declarations, String body) throws Exception {
        assertEquals("42", run(program(declarations, body)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "E_OWNERSHIP           | fnc f(rebind P p): P { return p; }              | val a = new P(); val q = f(a); return q.v;",
            "E_OWNERSHIP           | fnc f(rebind P p): P { return p; }              | val a = new P(); val q = f(borrow! a); return q.v;",
            "E_OWNERSHIP           | fnc f(mut P p): P { return p; }                 | val a = new P(); val q = f(borrow! a); return q.v;",
            "E_OWNERSHIP           | fnc f<T>(rebind T p): T { return p; }           | val a = new P(); val q = f(a); return q.v;",
            "E_OWNERSHIP           | H                                               | val a = new P(); val h = new H(a); return h.get();",
            "E_OWNERSHIP           | K                                               | val a = new P(); val K k = new Q(); return k.keep(a);",
            "E_BORROW_MUT_REQUIRED | fnc f(mut P p): void { set p.v <- 7; }          | val a = new P(); f(a); return a.v;",
            "E_MOVED               | fnc f(rebind P p): int { return p.v; }          | val a = new P(); val n = f(take! a); return a.v;",
            "E_MOVED               | fnc f(mut P p): int { return p.v; }             | val a = new P(); val n = f(take! a); return a.v;",
            "E_MOVED               | H                                               | val a = new P(); val h = new H(take! a); return a.v;",
            "E_BORROW              | fnc f(rebind P p, rebind P q): int { return 1; } | val a = new P(); return f(a, take! a);",
            // An unmarked parameter only borrows, so nothing can be handed over through it.
            "E_BORROW              | fnc f(P p): int { return p.v; }                 | val a = new P(); return f(take! a);",
            "E_BORROW              | fnc k(rebind P p): P { return p; } fnc f(P p): P { return k(take! p); } | val a = new P(); return f(a).v;",
            // Only `mut` allows writes.
            "E_MUTABILITY          | fnc f(rebind P p): void { set p.v <- 1; }       | val a = new P(); f(a); return a.v;",
            "E_MUTABILITY          | fnc f(rebind P p): P { set p.v <- 1; return p; } | val a = new P(); val q = f(take! a); return q.v;",
    })
    void rejects(String code, String declarations, String body) {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(program(declarations, body))));
        assertTrue(failure.getMessage().contains(code + ":"), failure.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '#', quoteCharacter = '`', value = {
            // The body keeps the function, in each spelling of its type.
            "fnc f(rebind (fnc(int) => int) g): (fnc(int) => int) { return |int n| -> g(n) + 1; } # val k = |int n| -> n * 2 + 1; val h = f(take! k); return h(20);",
            "fnc f(rebind fnc(int) => int g): (fnc(int) => int) { return |int n| -> g(n) + 2; }   # val h = f(|int n| -> n * 2); return h(20);",
            "fnc f(rebind (int) => int g): (fnc(int) => int) { return |int n| -> g(n) + 2; }      # val h = f(|int n| -> n * 2); return h(20);",
            "fnc f<A, B>(rebind (fnc(A) => B) g, A a): B { return g(a); }                         # return f<int, int>(|int n| -> n * 2, 21);",
            // A declared function is passed by name, without take!.
            "fnc d(int n): int { return n * 2; } fnc f(rebind (fnc(int) => int) g): (fnc(int) => int) { return |int n| -> g(n) + 2; } # val h = f(d); return h(20);",
    })
    void keepsFunctions(String declarations, String body) throws Exception {
        assertEquals("42", run(program(declarations, body)));
    }

    @Test
    void aKeptFunctionVariableNeedsTake() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(
                program("fnc f(rebind (fnc(int) => int) g): (fnc(int) => int) { return |int n| -> g(n); }",
                        "val k = |int n| -> n; val h = f(k); return h(1);"))));
        assertTrue(failure.getMessage().contains("E_OWNERSHIP:"), failure.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "rebind take! P p", "rebind borrow! P p", "rebind structural P p",
    })
    void signaturesNameNoOperator(String parameter) {
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> Parser.parse(PARCEL + "fnc f(" + parameter + "): int { return 1; }"));
        assertTrue(failure.getMessage().contains("E_SIGNATURE"), failure.getMessage());
    }

    @Test
    void anotherFileFollowsTheSameRules() throws Exception {
        Files.writeString(temp.resolve("lib.atto"), """
                define pub class P as
                  pub let int v = 42;
                end
                define pub class Shelf as
                  pub fnc keep(rebind P p): P { return p; }
                  pub fnc read(rebind P p): int { return p.v; }
                end
                pub fnc keep(rebind P p): P { return p; }
                pub fnc read(rebind P p): int { return p.v; }
                pub fnc change(mut P p): void { set p.v <- 42; }
                pub fnc replace(mut P p): P { set p.v <- 42; return p; }
                """);
        for (String call : new String[]{
                "val q = keep(take! a); return q.v;",
                "val q = replace(take! a); return q.v;",
                "val n = read(a); return n + a.v - 42;",
                "return read(take! a);",
                "change(borrow! a); return a.v;",
                "val s = new Shelf(); val q = s.keep(take! a); return q.v;",
                "val s = new Shelf(); val n = s.read(a); return n + a.v - 42;",
        }) assertEquals("42", run(importing(call)), call);
        for (String call : new String[]{
                "val q = keep(a); return q.v;",
                "val q = replace(borrow! a); return q.v;",
                "val s = new Shelf(); val q = s.keep(a); return q.v;",
        }) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> run(importing(call)), call);
            assertTrue(failure.getMessage().contains("E_OWNERSHIP:"), call + ": " + failure.getMessage());
        }
    }

    private static String importing(String body) {
        return """
                import class P from "./lib.atto";
                import class Shelf from "./lib.atto";
                import fnc keep from "./lib.atto";
                import fnc read from "./lib.atto";
                import fnc change from "./lib.atto";
                import fnc replace from "./lib.atto";
                """ + "fnc answer(): int { val a = new P(); " + body + " }\n"
                + "pub fnc main(): void { stdio.stdout.write(answer()); return; }\n";
    }

    private String run(String source) throws Exception {
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, source);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        return out.toString(StandardCharsets.UTF_8);
    }
}

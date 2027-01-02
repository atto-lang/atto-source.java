package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.compiler.OresCompiler;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** {@code try … end} as a value and {@code do try … end} as a statement (atto-spec try-value-form-v1). */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class TryValueTest {
    /** {@code risky(n)} gives n * 10 and throws for n over 2. */
    private static final String SUPPORT = """
            define class C as pub let mut int x = 1; end
            fnc risky(int n): int { if n > 2 do throw new Error("big"); fi return n * 10; }
            define class N as
              pub let int x;
              constructor(int x) { self.x = x; }
              pub up(): void { set self.x <- self.x + 1; }
            end
            fnc nothing(): void { }
            define class Lost extends Error as end
            async fnc later(int n): int {
              const ch = new Channel<int>(1); writech ch, n; let int v = readch ch; return risky(v);
            }
            """;
    private static final String MAIN = "pub fnc main(): int { return pick(1) * 1000 + pick(5); }\n";

    private static Arguments pick(String name, long expected, String body) {
        return Arguments.of(name, expected, "fnc pick(int n): int { " + body + " }\n" + MAIN);
    }

    /** As {@link #pick}, with two objects and a number to start from. */
    private static Arguments loan(String name, long expected, String body) {
        return pick(name, expected, LOAN + body);
    }
    private static final String LOAN = "let N a = new N(1); let N b = new N(2); let int k = 0; ";

    /** kinds(1) gives 1; 2, 3 and 4 throw a Low, a High and a plain Error. */
    private static final String TYPED = """
            define class Low extends Error as pub val int code; end
            define class High extends Error as pub val int code; end
            fnc kinds(int n): int {
              if n == 2 do throw! new Low("low", 2); fi
              if n == 3 do throw! new High("high", 30); fi
              if n == 4 do throw! new Error("plain"); fi
              return n;
            }
            """;

    private static Arguments typed(String name, long expected, String value) {
        return Arguments.of(name, expected, TYPED + "fnc pick(int n): int { let int v = " + value + "; return v; }\n"
                + "pub fnc main(): int { return pick(1) * 1000 + pick(2) * 100 + pick(3) * 10 + pick(4); }\n");
    }

    static List<Arguments> programs() {
        return List.of(
            pick("a value from either body", 10007, "let int v = try risky(n); catch (Error e) 7; end; return v;"),
            pick("a match gives the value of the body", 5009,
                "return try let int r = risky(n); match r over on 10 -> 5, default -> 6 end catch (e) 9 end;"),
            pick("a match gives the value of the catch", 10008,
                "return try risky(n); catch (e) match n over on 1 -> 7, default -> 8 end; end;"),
            pick("no semicolons", 10007, "let int v = try risky(n) catch (e) 7 end; return v;"),
            pick("return gives the value of the try", 12008,
                "let int v = try let int r = risky(n); return r + 1; catch (e) return 7; end; return v + 1;"),
            pick("finally runs after the value is computed", 115075,
                "let int log = 1; let int v = try risky(n) + log; catch (e) 7; finally set log <- 5; end; return v * 10 + log;"),
            pick("a try inside a try", 10009, "return try try risky(n) catch (e) risky(n + 1) end catch () 9 end;"),
            pick("a try inside a try, each with a semicolon", 10009, "return try try risky(n); catch (e) risky(n + 1); end; catch () 9; end;"),
            pick("a try in a catch, with a semicolon", 10009, "return try risky(n); catch (e) try risky(n + 1); catch () 9; end; end;"),
            pick("statements that end in a semicolon", 10009, "let int v = 0; do try set v <- risky(n); catch (e) set v <- 1; end; "
                + "try set v <- risky(n); catch (e) set v <- 9; end; return v;"),
            loan("a loan that starts in a part of a sum", 2002L,
                "set k <- k + try set b <- a; 1 catch (e) 2 end; return k + b.x;"),
            loan("a loan that changes in a part of a sum and in its handler", 31022L,
                "set k <- b.x * 10 + try set b <- a; risky(n) catch (e) set b <- a; b.x end; return k + b.x;"),
            loan("set of an object from either body", 10001, "set b <- try let N t = new N(risky(n)); t catch (e) new N(1) end; return b.x;"),
            loan("set of an object that moves", 1001, "set b <- try risky(n); take! a catch (e) new N(1) end; return b.x;"),
            loan("a loan that starts in the body and is used after it", 12002, "set k <- try set b <- a; risky(n) + b.x; catch (e) b.x end; return k + b.x;"),
            loan("a loan in the body of a let", 12004, "let int v = try set b <- a; risky(n) + b.x; catch (e) b.x + 2 end; return v + b.x;"),
            loan("a loan in the body of a return", 11007, "return try set b <- a; risky(n) + b.x; catch (e) b.x + 6 end;"),
            loan("a loan in catch", 12002, "set k <- try risky(n) catch (e) set b <- a; b.x end; return k + b.x;"),
            loan("a loan in finally", 11002, "set k <- try risky(n) catch (e) 1 finally set b <- a; end; return k + b.x;"),
            loan("a loan that is over before its owner moves", 12003, "set k <- try set b <- a; risky(n) + b.x; catch (e) 2 end; let N d = take! a; return k + d.x;"),
            pick("a try in the middle of a body", 9009,
                "return try let int a = try risky(n); catch (e) 3; end; risky(a); catch () 9 end;"),
            pick("a catch that throws fits any type", 10008,
                "return try try risky(n) catch (Error e) throw! new Error(\"again\"); end catch (e) 8 end;"),
            pick("an object from either body", 10001,
                "let mut C c = try let mut C t = new C(); set t.x <- risky(n); take! t catch (e) new C() end; return c.x;"),
            pick("an option", 10006, "let Option<int> o = try Some(risky(n)) catch (e) None end; "
                + "return match o over on Some(v) -> v, on None -> 6 end;"),
            pick("an argument", 9920, "return risky(try risky(n) catch (e) 1 end - 9);"),
            pick("in a loop", 10033, "let int s = 0; let int i = 0; while i < n do set i <- i + 1; "
                + "set s <- s + try risky(i) catch (e) 1 end; done return s;"),
            pick("set to arithmetic from either body", 9003,
                "let int v = 0; set v <- try (risky(n) - 1) catch (e) (risky(1) - 7) end; return v;"),
            pick("set to arithmetic from either arm of a match", 9002,
                "let int v = 0; set v <- match n over on 1 -> (risky(1) - 1), on _ -> (risky(1) - 8) end; return v;"),
            pick("in a lambda", 10005, "let f = |int k| -> int { return try risky(k) catch (e) k end; }; return f(n);"),
            Arguments.of("a returned enum takes its fields from either body", 10007, """
                define enum Slot { Empty, Full { item: C } }
                fnc wrap(int n): Slot {
                  val c = new C();
                  return try let int r = risky(n); Slot.Full { item: c } catch (e) Slot.Empty end;
                }
                fnc pick(int n): int { return match wrap(n) over on Full { item } -> item.x + 9, on Empty -> 7 end; }
                """ + MAIN),
            typed("the first catch that fits gives the value", 1234,
                "try kinds(n); catch (Low e) e.code; catch (High e) 3; catch (e) 4; end"),
            typed("a catch that returns its value, and finally", 1234,
                "try kinds(n); catch (Low e) return e.code; catch (High e) let int v = 3; v; catch () return 4; finally nothing(); end"),
            typed("an error that no catch fits goes to the try around it", 1234,
                "try try kinds(n); catch (Low e) e.code; end catch (High e) 3; catch (e) 4; end"),
            typed("a try with typed catches as the last statement of a body", 1234,
                "try try kinds(n); catch (Low e) e.code; catch (High e) 3; end catch (e) 4; end"),
            Arguments.of("typed catches around a wait", 1234L, TYPED + """
                async fnc wait(int n): int {
                  const ch = new Channel<int>(1); writech ch, n; let int v = readch ch; return kinds(v);
                }
                async fnc pick(int n): int { return try await wait(n); catch (Low e) e.code; catch (High e) 3; catch (e) 4; end; }
                pub async fnc main(): int {
                  return (await pick(1)) * 1000 + (await pick(2)) * 100 + (await pick(3)) * 10 + await pick(4);
                }
                """),
            pick("do try leaves the function", 10007, "do try let int r = risky(n); return r; catch (Error e) return 7; end"),
            pick("do try and the loop around it", 11022, "let int i = 0; while true do set i <- i + 1; "
                + "do try risky(i); if i eq n do break; fi catch (e) break; finally set i <- i + 10; end done return i;"),
            pick("the older statement without do", 10007, "try let int r = risky(n); return r; catch (Error e) return 7; end"),
            pick("a body that first drops a message", 1005, "const ch = new Channel<int>(3); writech ch, 1; writech ch, n; "
                + "return try do readch ch; (readch ch); catch (e) 2 end;"),
            Arguments.of("waiting in the body", 1007L, """
                pub async fnc main(): int {
                  let int a = try await later(1) catch (e) 7 end;
                  let int b = try await later(5) catch (e) 7 end;
                  return a * 100 + b;
                }
                """),
            Arguments.of("waiting in catch and finally", 2010L, """
                pub async fnc main(): int {
                  let int log = 0;
                  let int b = try await later(5) catch (e) await later(2) finally let int q = await later(1); set log <- q; end;
                  return b * 100 + log;
                }
                """));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("programs")
    void runs(String name, long expected, String source) throws Exception {
        try (Context context = Context.newBuilder("ores").allowAllAccess(false).build()) {
            assertEquals(expected, context.eval(Source.newBuilder("ores", SUPPORT + source, "main.atto").build()).asLong());
        }
    }

    private static Arguments no(String reason, String body) { return Arguments.of(reason, body); }

    static List<Arguments> wrong() {
        return List.of(
            no("expected INT", "let int v = try risky(n) catch (e) \"x\" end; return v;"),
            no("cannot leave a try value", "while true do let int v = try break; risky(n) catch (e) 1 end; done return 1;"),
            no("'return' may only stand at the end", "let int v = try if n > 1 do return 3; fi risky(n) catch (e) 1 end; return v;"),
            no("ends without an expression", "let int v = try risky(n) catch (e) let int k = 1; end; return v;"),
            no("ends without an expression", "let int v = try risky(n) catch (Error e) 1 end; "
                + "set v <- try risky(n) catch (Lost e) let int k = 1; catch (e) 2 end; return v;"),
            no("expected INT", "let int v = try risky(n) catch (Lost e) \"x\" catch (e) 2 end; return v;"),
            no("needs a known value", "let v = try nothing() catch (e) nothing() end; return 1;"),
            no("no body of this try gives a value", "let int v = try throw! new Error(\"a\"); catch (e) throw! new Error(\"b\"); end; return v;"),
            no("is a statement and gives no value", "let int v = try { risky(n); } catch (e) { 7; }; return v;"),
            no("takes no braces", "do try { return risky(n); } catch (e) { return 7; }"),
            no("one attempt that does not wait", "const ch = new Channel<int>(3); do try readch ch; catch (e) return 1; end return 2;"),
            no("E_CHANNEL_WORD", "const ch = new Channel<int>(3); let int v = try nb readch ch; 1 catch (e) 2 end; return v;"),
            no("E_CHANNEL_WORD", "const ch = new Channel<int>(3); do try nb! writech ch, 1; catch (e) return 1; end return 2;"),
            no("E_CHANNEL_WORD", "const ch = new Channel<int>(3); let f = nb try readch ch; return 1;"),
            no("E_CHANNEL_WORD", "const ch = new Channel<int>(3); nb do writech ch, 1; return 1;"),
            no("E_CHANNEL_WORD", "const ch = new Channel<int>(3); do nb readch ch; return 1;"),
            no("Borrow", "let C c = try let mut C t = new C(); borrow! t catch (e) new C() end; return c.x;"),
            no("E_MOVED", "let mut C a = new C(); let C c = try take! a catch (e) new C() end; return c.x + a.x;"),
            no("E_BORROW", LOAN + "set k <- try set b <- a; 1 catch (e) 2 end; let N d = take! a; return b.x + d.x;"),
            no("E_BORROW", LOAN + "set k <- try set b <- a; risky(n) catch (e) let N d = take! a; d.x end; return k + b.x;"),
            no("E_BORROW", LOAN + "set k <- try set b <- a; risky(n) catch (e) 1 finally a.up(); end; return k + b.x;"),
            no("E_BORROW", LOAN + "let N d = try set b <- a; take! a catch (e) new N(2) end; return d.x + b.x;"),
            no("E_LIFETIME", LOAN + "set k <- try let N t = new N(7); set b <- t; 1 catch (e) 2 end; return k + b.x;"),
            no("E_COPY_GRAPH_UNPROVEN", LOAN + "set b <- try a catch (e) new N(3) end; return b.x;"),
            no("unknown name 'k'", "let int v = try let int k = risky(1); k catch (e) k end; return v;"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("wrong")
    void isRefused(String reason, String body) {
        String source = SUPPORT + "fnc pick(int n): int { " + body + " }\n" + MAIN;
        var refusal = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(source));
        assertTrue(refusal.getMessage().contains(reason), refusal::toString);
    }
}

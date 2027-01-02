package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Named arguments of methods, constructors, generic and module functions (atto-spec chapter 03). */
class NamedMemberArgumentGuestTest {
    private static final String DECLARATIONS = """
            fnc say(int n): int { stdio.stdout.write(n); return n; }
            fnc look(borrow Box box, int n): int { return box.first + n; }
            fnc pick<T, U>(T first, U second): U { return second; }
            suspends fnc later(int a, int b): int { await process.sleep_async(1); return a - b; }
            define module Arith as
              pub fnc sub(int a, int b): int { return a - b; }
              pub fnc choose<T, U>(T first, U second): U { return second; }
            end
            define class Plain as
              pub let int first;
              pub let int second;
            end
            define class Cell<T> as
              pub let T held;
              pub let int tag;
            end
            define class Box as
              pub int first;
              pub int second;
              constructor(int first, int second) { self.first = first; self.second = second; }
              pub mtd mix(int a, int b): int { return self.first * 100 + a * 10 + b; }
              pub mtd swapped(int a, int b): int { return mix(b: a, a: b); }
              pub mtd pick<T, U>(T left, U right): T { return left; }
              pub static fnc sub(int a, int b): int { return a - b; }
            end
            define class Keep as
              pub List<int> items;
              pub int n;
              constructor(List<int> items, int n) { self.items = items; self.n = n; }
            end
            define interface Mixer as
              mtd mix(int a, int b): int;
            end
            define class Loud implements Mixer as
              pub mtd mix(int x, int y): int { return x * 10 + y; }
            end
            """;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private long run(String body) throws Exception {
        return program("pub fnc main(): int { " + body + " }");
    }

    private long program(String main) throws Exception {
        String source = DECLARATIONS + main;
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
        try (Context context = Context.newBuilder("ores").out(out)
                .option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "named.ores").build()).asLong();
        }
    }

    @Test
    void methodsBindByParameterName() throws Exception {
        assertEquals(123, run("const b = new Box(1, 0); return b.mix(b: 3, a: 2);"));
        assertEquals(123, run("const b = new Box(1, 0); return b.mix(b = 3, a = 2);"));
        assertEquals(123, run("const b = new Box(1, 0); return b.mix(2, b: 3);"));
        assertEquals(132, run("const b = new Box(1, 0); return b.swapped(2, 3);"));
        assertEquals(8, run("return Box.sub(b: 1, a: 9);"));
    }

    @Test
    void theReceiversDeclaredTypeNamesTheParameters() throws Exception {
        assertEquals(23, run("const Mixer m = new Loud(); return m.mix(b: 3, a: 2);"));
        assertEquals(23, run("const Loud m = new Loud(); return m.mix(y: 3, x: 2);"));
        refused("const Loud m = new Loud(); return m.mix(b: 3, a: 2);", "unknown named argument 'b'");
    }

    @Test
    void constructorsBindParametersOrFields() throws Exception {
        assertEquals(12, run("const b = new Box(second: 2, first: 1); return b.first * 10 + b.second;"));
        assertEquals(12, run("const b = new Plain(second: 2, first: 1); return b.first * 10 + b.second;"));
        assertEquals(74, run("const c = new Cell<>(tag: 4, held: 7); return c.held * 10 + c.tag;"));
        assertEquals(74, run("const List<int> l = [7]; const k = new Keep(n: 4, items: l); return k.items[0] * 10 + k.n;"));
    }

    @Test
    void genericAndModuleFunctionsBind() throws Exception {
        assertEquals(7, run("return pick(second: 7, first: \"x\");"));
        assertEquals(7, run("return pick<string, int>(second: 7, first: \"x\");"));
        assertEquals(8, run("return Arith.sub(b: 1, a: 9);"));
        assertEquals(7, run("return Arith.choose(second: 7, first: \"x\");"));
        assertEquals(7, run("const b = new Box(1, 2); return b.pick(right: \"x\", left: 7);"));
    }

    @Test
    void bareGenericAndModuleCallsBind() throws Exception {
        assertEquals(7, run("return pick second: 7 first=\"x\";"));
        assertEquals(8, run("return Arith.sub b=1 a: 9;"));
        assertEquals(7, run("const b = new Box(1, 2); return b.pick right=\"x\" left: 7;"));
    }

    @Test
    void bareSuspendingCallAwaitsArgumentOnce() throws Exception {
        assertEquals(8, program("""
                async fnc nine(): int { await process.sleep_async(1); return say(9); }
                pub suspends fnc main(): int { return later b: say(1) a=await nine(); }
                """));
        assertEquals("19", out.toString());
    }

    @Test
    void actorReceiverExecutesBareMethodCall() throws Exception {
        assertEquals(1, program("""
                define actor Worker as
                  mtd sub(int a, int b): int { return a - b; }
                  mtd receive(ActorMail<int> mail): void {
                    const n = self.sub b=1 a: mail.value;
                    stdio.stdout.write(n);
                    self.end();
                  }
                end
                pub async fnc main(): int {
                  const worker = spawn Worker();
                  worker.send(9);
                  await process.sleep_async(300);
                  return 1;
                }
                """));
        assertEquals("8", out.toString());
    }

    @Test
    void argumentsAreEvaluatedInSourceOrder() throws Exception {
        assertEquals(123, run("const b = new Box(1, 0); return b.mix(b: say(3), a: say(2));"));
        assertEquals(12, run("const b = new Box(second: say(5) - 3, first: say(4) - 3); return b.first * 10 + b.second;"));
        assertEquals(8, run("return Arith.sub(b: say(1), a: say(9));"));
        assertEquals("325419", out.toString());
    }

    @Test
    void suspendingCallsBind() throws Exception {
        assertEquals(8, program("""
                async fnc nine(): int { await process.sleep_async(1); return 9; }
                pub suspends fnc main(): int { return later(b: 1, a: await nine()); }
                """));
        assertEquals(123, program("""
                async fnc nine(): int { await process.sleep_async(1); return 9; }
                pub suspends fnc main(): int {
                  const b = new Box(second: 0, first: await nine() - 8);
                  return b.mix(b: 3, a: 2);
                }
                """));
    }

    @Test
    void anActorCallsItsOwnMethodByLabel() throws Exception {
        assertEquals(1, program("""
                define actor Worker as
                  mtd sub(int a, int b): int { return a - b; }
                  mtd receive(ActorMail<int> mail): void { stdio.stdout.write(self.sub(b: 1, a: mail.value)); self.end(); }
                end
                pub async fnc main(): int {
                  const worker = spawn Worker();
                  worker.send(9);
                  await process.sleep_async(300);
                  return 1;
                }
                """));
        assertEquals("8", out.toString());
    }

    @Test
    void importedAndExtensionCalleesBind(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("lib.atto"), """
                pub fnc sub(int a, int b): int { return a - b; }
                pub define class Crate as
                  pub int first;
                  pub int second;
                  pub constructor(int first, int second) { self.first = first; self.second = second; }
                  pub mtd mix(int a, int b): int { return self.first * 100 + a * 10 + b; }
                end
                """);
        Path entry = Files.writeString(temp.resolve("main.atto"), """
                import fnc sub from "./lib.atto";
                import class Crate from "./lib.atto";
                extension mtd (int self) add(int amount, int times): int { return self + amount * times; }
                pub fnc main(): int {
                  const b = new Crate(second: 0, first: 1);
                  const int n = 4;
                  stdio.stdout.write(sub(b: 1, a: 9));
                  stdio.stdout.write(imports::sub(b: 2, a: 9));
                  stdio.stdout.write(b.mix(b: 3, a: 2));
                  stdio.stdout.write(n.add(times: 3, amount: 2));
                  return 0;
                }
                """);
        LinkedProgramRunner.validate(entry);
        LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        assertEquals("8712310", out.toString());
    }

    @Test
    void writesAndMovesThroughALabelAreTracked() throws Exception {
        String counter = """
                define class Count as
                  pub let int v;
                  constructor(int v) { self.v = v; }
                end
                fnc bump(int by, mut Count n): int { n.v = n.v + by; return n.v; }
                define class Holder as
                  let mut Count n;
                  constructor(Count n) { self.n = take! n; }
                  pub mtd go(): int { return bump(n: borrow! self.n, by: 4); }
                end
                """;
        assertEquals(5, program(counter + "pub fnc main(): int { const mut h = new Holder(new Count(1)); return h.go(); }"));
        // `go` writes its object only inside a labelled argument, so it still needs a writable receiver.
        refusedProgram(counter + "pub fnc main(): int { const h = new Holder(new Count(1)); return h.go(); }", "E_MUTABILITY");
    }

    @Test
    void aClosurePassedByLabelCountsInAValueConditional() throws Exception {
        String run = "fnc run(int n, () => int f): int { return f() + n; }\n";
        for (String call : new String[] {"run(1, %s)", "run(f: %s, n: 1)"}) {
            String main = "pub fnc main(): int { return true ? " + call + " : 0; }";
            assertEquals(5, program(run + main.formatted("|| -> 4")));
            refusedProgram(run + main.formatted("|| -> { stdio.stdout.write(\"x\"); return 4; }"), "E_IF_EFFECT");
        }
    }

    private static void refused(String body, String reason) {
        refusedProgram("pub fnc main(): int { " + body + " }", reason);
    }

    private static void refusedProgram(String main, String reason) {
        String message = String.valueOf(assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.check(TypeChecker.check(Parser.parse(DECLARATIONS + main))), main).getMessage());
        assertTrue(message.contains(reason), message);
    }

    @Test
    void wrongLabelsAreRefused() {
        refused("const b = new Box(1, 2); return b.mix(c: 1, a: 9);", "unknown named argument 'c'");
        refused("const b = new Box(1, 2); return b.mix(a: 1, a: 9);", "duplicate named argument 'a'");
        refused("const b = new Box(second: 2, other: 1); return b.first;", "unknown named argument 'other'");
        refused("const b = new Plain(second: 2, first: \"x\"); return b.first;", "first");
        refused("return Box.sub(a: 9);", "arity 1");
        refused("const List<int> l = [1]; l.push(value: 2); return l[0];", "NAMED_CALL_BINDING_UNSUPPORTED");
        refused("const c = new Channel<int>(capacity: 1); return 0;", "NAMED_CALL_BINDING_UNSUPPORTED");
    }

    @Test
    void ownershipFollowsTheOrderTheArgumentsAreWritten() throws Exception {
        // `l` is read after it has moved into `items`, although `n` comes second by position too.
        refused("const List<int> l = [7]; const k = new Keep(items: l, n: l[0]); return k.n;", "E_MOVED");
        // Reading first and moving second is fine, and would be refused in parameter order.
        assertEquals(77, run("const List<int> l = [7]; const k = new Keep(n: l[0], items: l); return k.items[0] * 10 + k.n;"));
        refused("const Keep k = new Keep([1], 2); const b = new Keep(n: 1, items: k.items); return k.n;", "E_");
        assertEquals(6, run("const b = new Box(1, 2); return look(n: 5, box: borrow! b);"));
    }
}

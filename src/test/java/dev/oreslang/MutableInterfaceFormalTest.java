package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Functions that take a writable interface, such as {@code copy(mut Reader, mut Writer)}. */
final class MutableInterfaceFormalTest {
    @TempDir Path temp;

    private static final String COUNTER = """
            define pub interface Source as
              next(mut self)(): int;
              left(): int;
            end
            define pub class Counter implements Source as
              let mut int n = 0;
              pub next(mut self)(): int { self.n = self.n + 1; return self.n; }
              pub left(): int { return 9 - self.n; }
            end
            """;

    private String run(String source) throws Exception {
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, source);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, new ByteArrayOutputStream());
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private void rejects(String expected, String source) {
        Throwable error = assertThrows(IllegalArgumentException.class, () -> run(source));
        assertTrue(String.valueOf(error.getMessage()).contains(expected), error.getMessage());
    }

    @Test
    void writableLoanOfAClassSatisfiesItsInterface() throws Exception {
        assertEquals("37", run(COUNTER + """
                fnc pull(mut Source s): int { return s.next(); }
                fnc twice(mut Source s): int { pull(borrow! s); pull(borrow! s); return s.next(); }
                pub fnc main(): void {
                  let mut Counter c = new Counter();
                  stdio.stdout.write(twice(borrow! c));
                  stdio.stdout.write(c.left() + 1);
                  return;
                }
                """));
    }

    @Test
    void receiverSpellingsAreEquivalent() throws Exception {
        for (String member : new String[]{"add(mut self)(int by): int;", "add(mut self, int by): int;"}) {
            assertEquals("42", run("define pub interface Sum as " + member + " end\n" + """
                    define pub class Total implements Sum as
                      let mut int n = 40;
                      pub add(mut self)(int by): int { self.n = self.n + by; return self.n; }
                    end
                    fnc grow(mut Sum s): int { return s.add(2); }
                    pub fnc main(): void {
                      let mut Total t = new Total();
                      stdio.stdout.write(grow(borrow! t));
                      return;
                    }
                    """));
        }
    }

    @Test
    void importedGenericAndInheritedInterfacesWork() throws Exception {
        Files.writeString(temp.resolve("io.atto"), """
                define pub module io as
                  define pub interface Bytes as at(int i): int; end
                  define pub interface Cells extends Bytes as put(mut self)(int i, int v): bool; end
                  define pub interface Out<T> as send(mut self)(T value): Result<bool, int>; end
                  define pub interface Sink as write(mut self)(Bytes b): int; end
                end
                """);
        assertEquals("42 5", run("""
                import module io from "./io.atto";
                define pub class Cell implements io.Cells as
                  let mut int v = 0;
                  pub at(int i): int { return self.v + i; }
                  pub put(mut self)(int i, int v): bool { self.v = v; return true; }
                end
                define pub class Total implements io.Out<int>, io.Sink as
                  let mut int n = 0;
                  pub send(mut self)(int value): Result<bool, int> { self.n = self.n + value; return Ok(true); }
                  pub write(mut self)(io.Bytes b): int { self.n = self.n + b.at(1); return self.n; }
                  pub value(): int { return self.n; }
                end
                fnc fill(mut io.Cells c): bool { return c.put(0, 5); }
                fnc push(mut io.Out<int> out): bool {
                  match out.send(30) over on Ok(done_it) -> { return done_it; } on Err(e) -> { return false; } end
                }
                // The interface lends its ordinary arguments, so b can be passed twice.
                fnc both(mut io.Sink s, io.Bytes b): int { val int first = s.write(b); return first + s.write(b) - first; }
                pub fnc main(): void {
                  let mut Cell c = new Cell();
                  let mut Total t = new Total();
                  if fill(borrow! c) && push(borrow! t) do both(borrow! t, c); fi
                  stdio.stdout.write(t.value());
                  stdio.stdout.write(" ");
                  stdio.stdout.write(c.at(0));
                  return;
                }
                """));
    }

    /** The library imports nothing, so it cannot see that these bodies loop. */
    @Test
    void importedFunctionGetsTheResultOfALoopingImplementation() throws Exception {
        Files.writeString(temp.resolve("lib.atto"), """
                define pub module lib as
                  define pub interface Out as put(mut self)(int c): Result<int, int>; end
                  define pub interface In as get(int c): Result<int, int>; end
                  pub fnc send(mut Out out, int c): int {
                    match out.put(c) over on Ok(n) -> { return n; } on Err(e) -> { return -e; } end
                  }
                  pub fnc fetch(In input, int c): int {
                    match input.get(c) over on Ok(n) -> { return n; } on Err(e) -> { return -e; } end
                  }
                end
                """);
        assertEquals("4 3", run("""
                import module lib from "./lib.atto";
                define pub class Pipe implements lib.Out, lib.In as
                  let mut int used = 0;
                  pub put(mut self)(int c): Result<int, int> {
                    let mut int n = 0;
                    while n < c do self.used = self.used + 1; set n <- n + 1; done
                    return Ok(n);
                  }
                  pub get(int c): Result<int, int> {
                    let mut int n = 0;
                    while n < c && n < self.used do set n <- n + 1; done
                    return Ok(n);
                  }
                end
                pub fnc main(): void {
                  let mut Pipe p = new Pipe();
                  stdio.stdout.write(lib.send(borrow! p, 4));
                  stdio.stdout.write(" ");
                  stdio.stdout.write(lib.fetch(p, 3));
                  return;
                }
                """));
    }

    @Test
    void writableMemberNeedsAWritableLoan() {
        rejects("through immutable borrow 's'", COUNTER + """
                fnc pull(Source s): int { return s.next(); }
                pub fnc main(): void { let mut Counter c = new Counter(); pull(c); return; }
                """);
    }

    @Test
    void oneObjectCannotBeLentForWritingTwice() {
        rejects("overlapping mutable borrow", COUNTER + """
                fnc two(mut Source a, mut Source b): int { return a.next() + b.next(); }
                pub fnc main(): void {
                  let mut Counter c = new Counter();
                  two(borrow! c, borrow! c);
                  return;
                }
                """);
    }

    @Test
    void unrelatedClassAndWritableFieldViewAreRejected() {
        rejects("expected Borrow", COUNTER + """
                define pub class Other as let int q = 1; end
                fnc pull(mut Source s): int { return s.next(); }
                pub fnc main(): void { let mut Other o = new Other(); pull(borrow! o); return; }
                """);
        // A writable view with a field could store a wider value into it.
        rejects("expected Borrow", """
                define pub interface Named as v: int; end
                define pub class Item implements Named as pub let mut int v = 1; end
                fnc use_it(mut Named n): int { return 1; }
                pub fnc main(): void { let mut Item i = new Item(); use_it(borrow! i); return; }
                """);
    }

    @Test
    void implementationCannotKeepALentArgument() {
        rejects("E_LIFETIME: borrowed references cannot be assigned", """
                define pub class Value as let int x = 1; end
                define pub interface Holder as keep(mut self)(Value v): int; end
                define pub class Slot implements Holder as
                  let mut Value v = new Value();
                  pub keep(mut self)(Value v): int { self.v = v; return 1; }
                end
                pub fnc main(): void { return; }
                """);
    }

    @Test
    void addingAWritableReceiverChangesTheUnitAbi() {
        IncrementalCompiler compiler = new IncrementalCompiler();
        String source = "define pub interface Source as\n  next%s(): int;\nend\n";
        String read = compiler.compile(Map.of("a.atto", source.formatted("")))
                .units().get("a.atto").abiDigest();
        String write = compiler.compile(Map.of("a.atto", source.formatted("(mut self)")))
                .units().get("a.atto").abiDigest();
        assertNotEquals(read, write, "callers in other files must be checked again");
    }

    private static final String GENERIC = """
            define pub interface Items<T> as
              count(): int;
              total(): int;
            end
            define pub class Pair<T> implements Items<T> as
              pub let T item;
              pub let int size;
              pub constructor(T item, int size) { self.item = item; self.size = size; }
              pub count(): int { return 2; }
              pub total(): int { return self.size + 22; }
              pub shrink(): int { self.size = 1; return self.size; }
            end
            """;

    @Test
    void plainGenericParameterReadsAndTheCallerKeepsTheOwner() throws Exception {
        assertEquals("42 42 2", run(GENERIC + """
                fnc total(Items<int> items): int { return items.total(); }
                fnc direct(Pair<int> pair): int { return total(pair); }
                pub fnc main(): void {
                  let Pair<int> pair = new Pair<int>(7, 20);
                  stdio.stdout.write(total(pair));
                  stdio.stdout.write(" ");
                  stdio.stdout.write(direct(pair));
                  stdio.stdout.write(" ");
                  stdio.stdout.write(pair.count());
                  return;
                }
                """));
    }

    @Test
    void plainGenericParameterThatIsKeptTakesTheOwnerAndCannotBeWritten() throws Exception {
        rejects("E_MOVED", GENERIC + """
                fnc keep(Pair<int> pair): Pair<int> { return pair; }
                pub fnc main(): void {
                  let Pair<int> pair = new Pair<int>(7, 20);
                  let Pair<int> kept = keep(pair);
                  stdio.stdout.write(pair.count());
                  return;
                }
                """);
        rejects("E_MUTABILITY", GENERIC + """
                fnc spend(Pair<int> pair): int { return pair.shrink(); }
                pub fnc main(): void {
                  let mut Pair<int> pair = new Pair<int>(7, 20);
                  stdio.stdout.write(spend(pair));
                  return;
                }
                """);
    }

    @Test
    void plainGenericParameterThatEscapesStaysOwned() throws Exception {
        // Each body compiled before plain generic parameters could be loans.
        String program = GENERIC + """
                fnc hold<T>(T value): T { return value; }
                fnc captured(Pair<int> pair): (fnc() => int) { return || -> pair.total(); }
                fnc passed(Pair<int> pair): Pair<int> { return hold<Pair<int>>(pair); }
                pub fnc main(): void {
                  let read = captured(new Pair<int>(7, 20));
                  stdio.stdout.write(read());
                  stdio.stdout.write(" ");
                  stdio.stdout.write(passed(new Pair<int>(7, 1)).total());
                  return;
                }
                """;
        assertEquals("42 23", run(program));
    }
}

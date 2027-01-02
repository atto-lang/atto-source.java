package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** Nobody may give away an object that a function, a field or a caller still holds. */
@Timeout(60)
final class KeptObjectTest {
    private static final String BOX = """
            define class Box as
              pub let int n;
              constructor(int n) { self.n = n; }
              pub fnc read(): int { return self.n; }
            end
            """;

    private static long run(String program) {
        OresCompiler.parseAndTypeCheck(program);
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, program, "kept.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong();
        }
    }

    private static void refused(String reason, String program) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(program + "\npub fnc main(): int { return 0; }\n")).getMessage();
        assertTrue(message.contains("E_BORROW") && message.contains(reason), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {"throw! e;", "return take! e;", "val Error x = take! e; throw! x;"})
    void aFunctionThatCanRunAgainKeepsTheErrorInItsOption(String use) {
        refused("only reads 'failed'", """
                fnc make(rebind Option<Error> first): (fnc() => Error) {
                  let mut Option<Error> failed = take! first;
                  return || : Error -> {
                    match failed over
                      on Some(e) -> { USE }
                      on None -> { return new Error("none"); }
                    end
                  };
                }
                """.replace("USE", use));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "|| : Box -> { return take! b; }",
            "|| : Box -> take! b",
            "|| : Box -> { val Box x = take! b; return new Box(1); }",
            "|| : Box -> { val inner = || : int -> b.read(); return new Box(inner()); }"})
    void aFunctionKeepsAnyObject(String lambda) {
        refused("can be called again", BOX + "fnc make(rebind Box b): (fnc() => Box) { return LAMBDA; }".replace("LAMBDA", lambda));
    }

    @ParameterizedTest
    @ValueSource(strings = {"throw! e;", "return take! e;"})
    void aFieldKeepsWhatAMatchReads(String use) {
        refused("only reads 'self'", """
                define class Holder as
                  let mut Option<Error> failed;
                  constructor() { self.failed = None; }
                  pub fnc use(): Error {
                    match self.failed over
                      on Some(e) -> { USE }
                      on None -> { return new Error("none"); }
                    end
                  }
                end
                """.replace("USE", use));
    }

    @Test void aLentErrorCannotBeThrown() {
        refused("only lent", "fnc fail(Error e): int { throw! e; }");
    }

    private static final String STEP = BOX + """
            define class Step as
              pub let Option<Box> item;
              constructor(int n) { self.item = Some(new Box(n)); }
            end
            """;

    @Test void aFunctionMayTakeAValueOutOfAnObjectThatItOwns() {
        assertEquals(42, run(STEP + """
                fnc next(): Step { return new Step(7); }
                fnc given(rebind Step step): Box {
                  match take! step.item over on Some(v) -> { return take! v; } on None -> { return new Box(0); } end
                }
                fnc local(): Box {
                  val step = new Step(14);
                  match take! step.item over on Some(v) -> { return take! v; } on None -> { return new Box(0); } end
                }
                fnc fresh(): Box {
                  match next().item over on Some(v) -> { return take! v; } on None -> { return new Box(0); } end
                }
                pub fnc main(): int { return given(new Step(21)).read() + local().read() + fresh().read(); }
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "match take! step.item over on Some(v) -> { val Box b = take! v; set sum <- sum + b.n; } on None -> { } end",
            "set sum <- sum + read(step);"})
    void aTakenPartIsGoneFromItsOwner(String later) {
        String message = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(STEP + """
                fnc read(Step s): int { return 1; }
                pub fnc main(): int {
                  val step = new Step(21);
                  let mut int sum = 0;
                  match take! step.item over on Some(v) -> { val Box b = take! v; set sum <- b.n; } on None -> { } end
                  LATER
                  return sum;
                }
                """.replace("LATER", later))).getMessage();
        assertTrue(message.contains("E_MOVED") && message.contains("'step.item'"), message);
    }

    @Test void aLentObjectKeepsItsParts() {
        refused("only reads 'step'", STEP + """
                fnc item_of(Step step): Box {
                  match step.item over on Some(v) -> { return take! v; } on None -> { return new Box(0); } end
                }
                """);
    }

    @Test void aLambdaLentForOneCallReadsWhatTheFunctionAroundItKeeps() {
        assertEquals(42, run(BOX + """
                fnc twice(fnc() => int f): int { return f() + f(); }
                fnc make(rebind Box b): (fnc() => int) { return || : int -> twice(|| : int -> b.read()); }
                pub fnc main(): int { val f = make(new Box(21)); return f(); }
                """));
    }

    @Test void readingLendingAndCopyingInARepeatedFunctionStayAllowed() {
        assertEquals(42, run(BOX + """
                fnc add(Box b, int n): int { return b.read() + n; }
                fnc make(rebind Box b): (fnc(int) => int) { return |int n| -> add(b, n) + b.read(); }
                pub fnc main(): int { val f = make(new Box(10)); return f(0) + f(2); }
                """));
    }

    @Test void aRepeatedFunctionMayTakeElementsOutOfAListThatItKeeps() {
        assertEquals(42, run("""
                fnc make(rebind Array<Error> all): (fnc() => Option<Error>) {
                  let mut Array<Error> left = take! all;
                  return || : Option<Error> -> left.pop();
                }
                pub fnc main(): int {
                  val f = make([new Error("b"), new Error("a")]);
                  val first = f().unwrap();
                  val second = f().unwrap();
                  return if first.message == "a" && second.message == "b" && f().is_none() then 42 else 1 fi;
                }
                """));
    }

    @Test void anOwnedOrFreshErrorCanStillBeThrown() {
        assertEquals(42, run("""
                fnc value_step(rebind Result<Option<int>, Option<Error>> signal): int {
                  match take! signal over
                    on Ok(v) -> { return v.unwrap_or(0); }
                    on Err(cause) -> {
                      match take! cause over
                        on Some(e) -> { throw! e; }
                        on None -> { return 0; }
                      end
                    }
                  end
                }
                fnc fresh(Channel<Error> ch): int {
                  match (try readch ch) over
                    on Some(cause) -> { throw! cause; }
                    on None -> { return 0; }
                  end
                }
                pub fnc main(): int {
                  let mut int seen = 0;
                  try { val x = value_step(Err(Some(new Error("one")))); } catch (e) { if e.message == "one"; do set seen <- seen + 21; fi }
                  val Channel<Error> ch = Channel.new<Error>(1);
                  val sent = try writech ch, new Error("two");
                  try { val y = fresh(ch); } catch (e) { if e.message == "two"; do set seen <- seen + 21; fi }
                  return seen;
                }
                """));
    }
}

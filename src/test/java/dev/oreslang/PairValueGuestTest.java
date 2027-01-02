package dev.oreslang;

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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * `Pair<V>` and `key := value` (atto-spec pair-literals-and-bindings-v3).
 * The programs are those of atto-source.cranelift tests/nominal_pairs.rs.
 */
final class PairValueGuestTest {
    @TempDir Path dir;
    private int programs;

    private static String main(String body) {
        return "fnc answer(): int { " + body + " }";
    }

    /** Runs a program whose function `answer` gives a number. */
    private String run(String source, String... rows) throws Exception {
        Path folder = Files.createDirectory(dir.resolve("p" + programs++));
        if (rows.length > 0) Files.writeString(folder.resolve("rows.atto"), rows[0]);
        Path file = Files.writeString(folder.resolve("main.atto"),
                source + "\npub fnc main(): void { stdio.println(answer()); return; }\n");
        var output = new ByteArrayOutputStream();
        var errors = new ByteArrayOutputStream();
        LinkedProgramRunner.run(file, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), output, errors);
        return output.toString().strip();
    }

    private void refused(String source, String reason) {
        var failure = assertThrows(Exception.class, () -> run(source), source);
        assertTrue(String.valueOf(failure.getMessage()).contains(reason), () -> source + "\n" + failure.getMessage());
    }

    @Test void theSpellingsOfOnePairAreEqual() throws Exception {
        for (String declaration : new String[] {
                "const x := 5;",
                "const x = x := 5;",
                "const x = \"x\" := 5;",
                "const x = Pair.of(\"x\", 5);",
                "const x = Pair.of<int>(\"x\", 5);",
                "const Pair<int> x = x := 5;",
                "const Pair<string, int> x = x := 5;",
                "const x: Pair<int> = x := 5;",
                "val x := 5;",
                "let x := 5;",
                "const x = (x := 5);"
        }) assertEquals("5", run(main(declaration + " return x.key == \"x\" ? x.value : 99;")), declaration);
    }

    @Test void theLeftNameIsTheKeyAndIsNotRead() throws Exception {
        assertEquals("5", run(main("const x = y := 5; return x.key == \"y\" ? x.value : 99;")));
        assertEquals("12", run(main("val y = 7; val x = y := 5; return x.key == \"y\" ? x.value + y : 99;")));
        assertEquals("42", run(main("val n = 21; val x := n + n; return x.value;")));
        assertEquals("3", run(main("val x := 1 < 2 ? 3 : 4; return x.value;")));
        assertEquals("6", run(main("let x := 5; set x <- y := 6; return x.key == \"y\" ? x.value : 99;")));
    }

    @Test void aPairIsPassedReturnedAndEvaluatedOnce() throws Exception {
        assertEquals("7231", run("""
                define class Counter as pub let int n = 0; end
                fnc next(mut Counter c): int { c.n = c.n + 1; return c.n; }
                fnc total(Pair<int> p, int more): int { return p.value + more; }
                fnc named(rebind String key, int n): Pair<int> { return Pair.of(take! key, n); }
                fnc answer(): int {
                  let mut c = new Counter();
                  const x := next(borrow! mut c);
                  val r = named("k", 30);
                  if r.key != "k" do return 99; fi
                  return total(a := 4, 3) * 1000 + total(x, x.value) * 100 + r.value + c.n;
                }"""));
    }

    @Test void aPairOwnsItsValue() throws Exception {
        assertEquals("19036", run("""
                define class Box as pub let int n; end
                fnc unpack(rebind Pair<Box> p): int { return p.value.n; }
                fnc answer(): int {
                  const text := "ab";
                  const yes := true;
                  let Array<int> items = [1, 2, 3];
                  val list := take! items;
                  let sum = 0;
                  for (let int i = 0; i < 20; set i <- i + 1) {
                    val box := new Box(i);
                    set sum <- sum + unpack(take! box);
                  }
                  val nested = outer := (inner := 6);
                  if text.value != "ab" || !yes.value || nested.value.key != "inner" do return 99; fi
                  return sum * 100 + list.value.size * 10 + nested.value.value;
                }"""));
    }

    @Test void theNamePairCanBelongToTheProgram() throws Exception {
        assertEquals("512", run("""
                define struct Pair as int key; int value; end
                fnc answer(): int {
                  val p = Pair{key: 1, value: 2};
                  const x := 5;
                  return x.key == "x" ? x.value * 100 + p.key * 10 + p.value : 99;
                }"""));
        assertEquals("4", run("""
                define class Pair<A, B> as pub val A first; pub val B second; end
                fnc answer(): int { val p = new Pair<int, bool>(4, true); return p.second ? p.first : 99; }"""));
    }

    @Test void genericCodeUsesPairs() throws Exception {
        assertEquals("95", run("""
                fnc keyed<T>(rebind T value): Pair<T> { return item := take! value; }
                fnc value_of<T>(rebind Pair<T> p): Option<T> { return Some(take! p.value); }
                fnc longest(Array<Pair<int>> items): int {
                  let best = 0;
                  for (let int i = 0; i < items.size; set i <- i + 1) {
                    if items[i].value > best do set best <- items[i].value; fi
                  }
                  return best;
                }
                fnc answer(): int {
                  let Array<Pair<int>> items = [a := 3, b := 9, c := 4];
                  val one = keyed(5);
                  val word = keyed("abc");
                  if word.value != "abc" || one.key != "item" do return 99; fi
                  return longest(items) * 10 + one.value;
                }"""));
    }

    @Test void eachPairFreesItsValue() throws Exception {
        assertEquals("300", run("""
                fnc filled(int n): Pair<Array<int>> {
                  let Array<int> items = [n, n + 1];
                  return items := take! items;
                }
                fnc answer(): int {
                  let sum = 0;
                  for (let int i = 0; i < 100; set i <- i + 1) {
                    val p = filled(i);
                    let Array<int> more = [i];
                    val q := take! more;
                    set sum <- sum + p.value.size + q.value.size;
                  }
                  return sum;
                }"""));
    }

    @Test void aProgramWithPairsIsStillOneFile() throws Exception {
        assertEquals("4", run("""
                define type Count = Pair<string, int>;
                define class Inner as pub let int n = 4; end
                define class Outer as pub val mut Inner inner = new Inner(); end
                fnc answer(): int {
                  const outer = new Outer();
                  const Count y = y := outer.inner.n;
                  return y.value;
                }"""));
    }

    @Test void filesShareOnePairType() throws Exception {
        assertEquals("1235", run("""
                import namespace rows from "./rows.atto";
                fnc answer(): int {
                  const y := 5;
                  const made = rows.made(30);
                  const row = rows.row(200);
                  const Pair<int> again = rows.made(1000);
                  return rows.value_of(y) + made.value + row.value.n + again.value;
                }""", """
                define pub class Row as pub let int n; end
                pub fnc made(int n): Pair<int> { return made := n; }
                pub fnc value_of(Pair<int> p): int { return p.value; }
                pub fnc row(int n): Pair<Row> { return row := new Row(n); }"""));
        // The other file's own Pair stays its own.
        assertEquals("57", run("""
                import namespace rows from "./rows.atto";
                fnc answer(): int { const y := 5; return y.value * 10 + rows.own().n; }""", """
                define pub class Pair as pub val int n; end
                pub fnc own(): Pair { return new Pair(7); }"""));
    }

    @Test void aPairIsNotItsValue() {
        refused(main("const x := 5; return x;"), "expected INT");
        refused(main("const x := 5; const int n = x; return n;"), "expected INT");
        refused(main("const x := 5; return x + 1;"), "operator '+'");
        refused(main("const Pair<bool> x = x := 5; return 0;"), "initializer for x");
        refused(main("let x := 5; set x <- 6; return 0;"), "assignment to x");
        refused("fnc f(int n): int { return n; } " + main("return f(x := 5);"), "expected INT");
    }

    @Test void wrongPairsAreRefused() {
        refused(main("const x = a := b := 5; return 0;"), "E_PAIR_CHAIN");
        refused(main("const x := y := 5; return 0;"), "E_PAIR_CHAIN");
        refused(main("const x := x; return 0;"), "unknown name 'x'");
        refused(main("const x := 5; const x := 6; return 0;"), "duplicate binding");
        refused(main("let x := 5; let x := 6; return 0;"), "duplicate binding");
        refused(main("let x := 5; x.value = 6; return 0;"), "cannot reassign fixed");
        refused(main("let x := 5; x.key = \"y\"; return 0;"), "cannot reassign fixed");
        refused(main("val x = Pair.of(\"a\"); return 0;"), "E_ARITY");
        refused(main("val x = Pair.of(\"a\", 1, 2); return 0;"), "E_ARITY");
        refused(main("val x = Pair.of(1, 2); return 0;"), "expected STRING");
        refused(main("val x = 1 := 2; return 0;"), "E_PAIR_KEY");
        refused(main("val x = 1 + a := 2; return 0;"), "E_PAIR_KEY");
        refused(main("const Pair<int, int> x = a := 5; return 0;"), "E_TYPE");
        refused(main("const x : = 5; return 0;"), "expected name");
        refused(main("val Pair = 42; val p = Pair.of(\"a\", 5); return 0;"), "unknown int member 'of'");
    }

    private static final String ROWS = """
            pub fnc made(int n): Pair<int> { return made := n; }
            pub fnc value_of(Pair<int> p): int { return p.value; }
            """;
    private static final String BOX = "define class Box as pub let int n; end\n";

    @Test void aFileWithItsOwnPairUsesTheBuiltInOneOfAnotherFile() throws Exception {
        assertEquals("42", run("""
                import namespace rows from "./rows.atto";
                define class Pair as pub val int n; end
                fnc answer(): int {
                  const a := 2;
                  val p = new Pair(10);
                  return rows.value_of(a) + rows.made(30).value + p.n;
                }""", ROWS));
        assertEquals("42", run("""
                import fnc made from "./rows.atto";
                import fnc value_of from "./rows.atto";
                define class Pair<A> as pub val A first; end
                fnc answer(): int {
                  const a := 2;
                  val p = new Pair<int>(10);
                  return value_of(a) + made(30).value + p.first;
                }""", ROWS));
        String row = "define pub class Row as pub val Pair<int> cell; end";
        assertEquals("42", run("""
                import class Row from "./rows.atto";
                define class Pair<A> as pub val A first; end
                fnc answer(): int { val r = new Row(one := 41); return r.cell.value + 1; }""", row));
        var mixed = assertThrows(Exception.class, () -> run("""
                import class Row from "./rows.atto";
                define class Pair<A> as pub val A first; end
                fnc answer(): int { val r = new Row(one := 41); val Pair<int> own = r.cell; return own.first; }""", row));
        assertTrue(mixed.getMessage().contains("initializer for own"), mixed::getMessage);
    }

    @Test void aFileThatOnlyReceivesPairsNeedsNoDeclaration() throws Exception {
        assertEquals("42", run("""
                import namespace rows from "./rows.atto";
                fnc answer(): int { return rows.made(42).value; }""", ROWS));
    }

    @Test void takingTheValueUsesUpThePair() throws Exception {
        assertEquals("43", run(BOX + """
                fnc out(rebind Pair<Box> p): Box { return take! p.value; }
                fnc answer(): int {
                  val b = new Box(4);
                  val p := take! b;
                  val q = out(take! p);
                  val w := new Box(3);
                  val z = take! w.value;
                  return q.n * 10 + z.n;
                }"""));
        refused(BOX + main("val w := new Box(3); val z = take! w.value; val y = take! w.value; return z.n;"), "E_MOVED");
        refused(BOX + main("val w := new Box(3); val z = take! w.value; return w.value.n;"), "E_MOVED");
        refused(BOX + main("val w := new Box(3); let s = 0; for (let int i = 0; i < 2; set i <- i + 1) "
                + "{ val z = take! w.value; set s <- s + z.n; } return s;"), "E_MOVED");
        refused(BOX + "fnc out(Pair<Box> p): Box { return take! p.value; }\n"
                + main("val w := new Box(3); val z = out(w); return z.n;"), "is lent to this function");
        refused(main("val w := 3; val k = take! w.key; return 1;"), "cannot rt take");
    }

    @Test void computedValuesAndNamedArguments() throws Exception {
        assertEquals("-2", run(main("val n = 3; val a := n > 2; val b := Integer.rem(n, 2); val c := !a.value; "
                + "val d := -n; if a.value && !c.value do return b.value + d.value; fi return 99;")));
        assertEquals("32", run("fnc foo(Pair<int> x, int m): int { return x.value + m; }\n"
                + main("const y := 5; return foo(x = \"x\" := 5, m = 3) + foo(x = y, m = 3) + foo(x: y, m: 3) + foo(x := 5, 3);")));
    }

    @Test void recordsAndMapsReadPairs() throws Exception {
        assertEquals("4", run(main("val r = Record.of(a := 1, b := 2); val Map<string, int> m = Map.of(k := 7); return r.a + r.b + m.size;")));
        assertEquals("2", run(main("val r = Record.of(a := (b := 2)); return r.a.value;")));
        refused(main("val r = Record.of(a := b := 2); return 1;"), "E_PAIR_CHAIN");
        refused(main("val Map<string, int> m = Map.of(a := b := 2); return 1;"), "E_PAIR_CHAIN");
    }

    @Test void parenthesesGroupPairsOrMakeATuple() throws Exception {
        assertEquals("12", run(main("val t = (a := 1, b := 2); return t[0].value * 10 + t[1].value;")));
    }

    @Test void aPairPrintsItsKeyAndValue() throws Exception {
        assertEquals("Pair(x, 5)\n1", run(main("const x := 5; stdio.println(x); return 1;")));
    }

    @Test void aNamedFieldCanStoreAPair() throws Exception {
        assertEquals("42", run(main("val r = { item = age := 40, n: two := 2 }; return r.item.value + r.n.value;")));
        refused(main("val r = { item = a := b := 2 }; return 1;"), "E_PAIR_CHAIN");
        String polls = """
                pub define enum Poll { Ready { item: Pair<int> }, Pending }
                pub fnc poll(int n): Poll { if (n > 0) { return Poll.Ready { item: count := n }; } return Poll.Pending; }
                """;
        assertEquals("42", run("""
                import * as lib from "./rows.atto";
                fnc total(lib.Poll p): int { return match p over on Ready { item } -> item.value, on Pending -> 0 end; }
                fnc answer(): int {
                  val a = lib.poll(38); val b = lib.poll(0); val c = lib.Poll.Ready { item: two := 4 };
                  return total(a) + total(b) + total(c);
                }""", polls));
    }
}

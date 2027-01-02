package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Structs (atto-spec language/map-of-entries-and-nominal-structs-v1.md), their impl blocks and their columns. */
class NominalStructTest {
    @TempDir Path temp;

    private static void check(String source) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
    }

    private static void gives(long expected, String source) throws Exception {
        check(source);
        try (Context context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
            assertEquals(expected, context.eval(Source.newBuilder("ores", source, "s.atto").build()).asLong(), source);
        }
    }

    private static void refused(String code, String source) {
        String message = String.valueOf(
                assertThrows(IllegalArgumentException.class, () -> check(source), source).getMessage());
        assertTrue(message.contains(code), code + " expected in: " + message);
    }

    private static String main(String declared, String body) {
        return declared + "\npub fnc main(): int { " + body + " }\n";
    }

    @Test void aStructMayHaveTypeParameters() throws Exception {
        gives(1_349_127, """
                define struct Box<T> as pub let T item; end
                define struct Two<A, B> as { pub let A a; pub let B b; }
                impl Box<T> as
                  pub mtd put(mut self)(T next): void { set self.item <- take! next; return; }
                end
                fnc made<T>(T value): Two<T, int> { return Two<T, int> { b: 7, a: take! value }; }
                pub fnc main(): int {
                  const nested = Box<Box<int>> { item: Box<int> { item: 9 } };
                  const mut text = Box<String> { item: "a" };
                  text.put("abcd");
                  const two = made("k");
                  const int a = 3; const int b = 5;
                  if (a < b) { return 1349000 + text.item.length * 10 + nested.item.item + two.b + two.a.length * 71; }
                  return 0;
                }
                """);
    }

    @Test void aModuleMayDeclareStructs() throws Exception {
        gives(1_239, """
                define pub module shapes as
                  pub define struct Box<T> as pub val T item; end
                  pub define struct Point as pub let int x; pub let int y; end
                  pub fnc boxed(int n): Box<int> { return Box<int> { item: n }; }
                end
                pub fnc main(): int {
                  const box = shapes.Box<int> { item: 2 };
                  const mut point = shapes.Point { y: 3, x: 1 };
                  set point.y <- 4;
                  const shapes.Box<int> made = shapes.boxed(9);
                  return 1000 + box.item * 100 + point.x * 10 + point.y * 5 + made.item;
                }
                """);
    }

    @Test void rowsOfAStructWithTypeParameters() throws Exception {
        gives(1_537, """
                define inverted struct Entry<K, V> as pub let K key; pub let V value; end
                fnc fill<T>(mut InvertedArray<Entry<T, int>> es, T key): void { es.push(take! key, 7); return; }
                pub fnc main(): int {
                  const mut es = new InvertedArray<Entry<String, int>>();
                  fill(borrow! mut es, "k");
                  es.push(Entry<String, int> { value: 5, key: "b" });
                  es.insert(0, "z", 3);
                  for (borrow! mut e of es) { set e.value <- e.value + 0; }
                  es.sort_by_key(|e| -> e.key);
                  const mut flags = new InvertedArray<Entry<bool, double>>();
                  flags.push(true, 1.5);
                  if (flags[0].key && es[1].key == "k") { return 1000 + es[0].value * 100 + es[2].value * 10 + es[1].value; }
                  return 0;
                }
                """);
    }

    @Test void everyTypeArgumentOfAnInvertedStructFitsAColumn() {
        String declared = """
                define inverted struct Entry<K> as pub let K key; pub let int n; end
                define inverted class Row<K> as pub let K key; end
                define class Obj as pub let int a; end
                define enum Kind as Plain, Named: String end
                """;
        for (String argument : new String[] {"Obj", "Kind", "Array<int>"}) {
            refused("E_INVERTED_FIELD: field 'Entry.key'",
                    main(declared, "const mut es = new InvertedArray<Entry<" + argument + ">>(); return es.size;"));
            refused("E_INVERTED_FIELD: field 'Row.key'",
                    main(declared, "const mut rs = new InvertedArray<Row<" + argument + ">>(); return rs.size;"));
        }
        check(main(declared, "const mut es = new InvertedArray<Entry<double>>(); return es.size;"));
    }

    @Test void theTypeArgumentsOfALiteralAreWritten() {
        String two = "define struct Two<A, B> as pub let A a; pub let B b; end";
        refused("E_GENERIC: write the type arguments, as in Two<A, B> { field: value }",
                main(two, "const t = Two { a: 1, b: 2 }; return t.a;"));
        refused("class Two expects 2 type argument(s), got 1", main(two, "const t = Two<int> { a: 1, b: 2 }; return t.a;"));
        refused("constructor field a has type", main(two, "const t = Two<int, int> { a: true, b: 2 }; return t.b;"));
        refused("E_STRUCT: field b of Two has no value", main(two, "const t = Two<int, int> { a: 1 }; return t.a;"));
        refused("type argument", main("define struct P as pub let int a; end", "const p = P<int> { a: 1 }; return p.a;"));
        refused("E_STRUCT: C is a class", main("define class C<T> as pub let T a; end", "const c = C<int> { a: 1 }; return c.a;"));
    }

    @Test void aLiteralGivesEveryFieldInAnyOrder() throws Exception {
        // The values are computed in the order in which they are written.
        gives(12, """
                define struct P as int x; y: int; end
                define pub class Counter as
                  pub let int n = 0;
                  pub next(): int { self.n = self.n + 1; return self.n; }
                end
                pub fnc main(): int {
                  const mut c = new Counter();
                  val p = P{y: c.next(), x: c.next()};
                  return p.y * 10 + p.x;
                }
                """);
        String point = "define struct S as int x; let y: int; end";
        gives(5, main(point, "const mut s = S{x: 1, y: 2,}; s.y = 4; val t = take! s; return t.x + t.y;"));
        refused("E_STRUCT", main(point, "val s = new S(1, 2); return 0;"));
        refused("E_STRUCT: field y of S has no value", main(point, "val s = S{x: 1}; return 0;"));
        refused("E_STRUCT: S has no field z", main(point, "val s = S{x: 1, y: 2, z: 3}; return 0;"));
        refused("E_STRUCT", main(point, "val s = S{x: 1, x: 2}; return 0;"));
        refused("field x", main(point, "val s = S{x: true, y: 1}; return 0;"));
        refused("immutable", main(point, "const mut s = S{x: 1, y: 2}; s.x = 2; return 0;"));
        refused("duplicate field", main("define struct S as int x; int x; end", "return 0;"));
        refused("E_STRUCT", main("define struct S as let int x = 1; end", "return 0;"));
        refused("E_STRUCT", main("define struct S as let int x; twice(): int { return 2; } end", "return 0;"));
    }

    @Test void structsAreNominalAndMayHoldOtherStructs() throws Exception {
        gives(9, """
                define struct P as int x; String name; end
                define struct Line as let P a; P b; end
                pub fnc main(): int {
                  val a = P{x: 4, name: "a"};
                  const mut l = Line{b: P{x: 5, name: "b"}, a: take! a};
                  return l.a.x + l.b.x;
                }
                """);
        String two = "define struct A as pub int x; end\ndefine struct B as pub int x; end\nfnc f(B b): int { return b.x; }";
        gives(3, main(two, "return f(B{x: 3});"));
        assertThrows(IllegalArgumentException.class, () -> check(main(two, "return f(A{x: 3});")));
        refused("E_MOVED", main("define struct S as int x; end\ndefine struct L as S a; S b; end",
                "val s = S{x: 1}; val l = L{a: take! s, b: take! s}; return 0;"));
    }

    @Test void anImplBlockAddsMethods() throws Exception {
        String sensor = """
                impl Sensor as
                  pub mtd up(): void { self.value = self.value + 1; return; }
                  pub mtd add(mut self)(int by): void { self.value = self.value + by; return; }
                end
                define struct Sensor as let value: int; end
                impl Sensor as
                  pub mtd reading(): int { return self.value * self.scale(); }
                  mtd scale(): int { return 2; }
                end
                """;
        gives(28, main(sensor, "const mut s = Sensor{value: 3}; s.up(); s.add(10); return s.reading();"));
        refused("E_MUTABILITY", main(sensor + "fnc f(Sensor s): int { s.up(); return 0; }", "return f(Sensor{value: 3});"));
        refused("private method", main(sensor, "val s = Sensor{value: 3}; return s.scale();"));
        gives(20, main("""
                impl Counter as
                  pub mtd base_value(): int { return 10; }
                  pub mtd double_value(): int { return self.base_value() * 2; }
                end
                define class Counter as pub val int n = 0; end
                """, "val c = new Counter(); return c.double_value();"));
        gives(6, main("""
                define pub class Pair<T, U> as
                  pub let T first; pub let U second;
                  pub constructor(T first, U second) { self.first = first; self.second = second; }
                end
                impl Pair<T, U> as pub mtd twice(int n): int { return n * 2; } end
                """, "val p = new Pair<int, bool>(1, true); return p.twice(3);"));
        gives(32, main("""
                define interface HasArea as area(): int; end
                define struct Box implements HasArea as int w; int h; end
                impl Box as pub mtd area(): int { return self.w * self.h; } end
                fnc twice(HasArea a): int { return a.area() * 2; }
                """, "val b = Box{w: 4, h: 4}; return twice(b);"));
    }

    @Test void anImplBlockHoldsOnlyMethodsOfItsOwnFile() {
        String s = "define struct S as int x; end ";
        refused("E_IMPL", main(s + "impl S as end", "return 0;"));
        refused("E_IMPL", main(s + "impl S as pub fnc f(): int { return 1; } end", "return 0;"));
        refused("E_IMPL", main(s + "impl S as pub mtd (self: S) f(): int { return 1; } end", "return 0;"));
        refused("E_IMPL", main(s + "define interface I as f(): int; end impl S implements I as pub mtd f(): int"
                + " { return 1; } end", "return 0;"));
        refused("duplicates a method", main(
                s + "impl S as mtd f(): int { return 1; } end impl S as mtd f(): int { return 2; } end", "return 0;"));
        refused("does not name a class", main("impl Unknown as mtd f(): int { return 1; } end", "return 0;"));
        refused("E_IMPL", main("define actor A as receive(ActorMail<int> mail): void { return; } end "
                + "impl A as mtd f(): void { return; } end", "return 0;"));
        refused("E_IMPL", main("define class P<T> as pub val T a; end impl P<U> as pub mtd f(): int { return 1; } end",
                "return 0;"));
    }

    @Test void rowsOfStructsAreStoredInColumns() throws Exception {
        gives(1467, """
                define inverted struct Point as let x: int; let y: int; end
                impl Point as
                  pub mtd total(): int { return self.x + self.y; }
                  pub mtd shift(int by): void { self.x = self.x + by; return; }
                end
                pub fnc main(): int {
                  const mut ps = new InvertedArray<Point>();
                  ps.push(Point{y: 2, x: 1}); ps.push(3, 4);
                  for (borrow! mut p of ps) { p.shift(10); }
                  ps[1] = Point{x: ps[1].x, y: 7};
                  ps[0].y = ps[0].y + 1;
                  return ps[0].total() * 100 + ps[1].total() + ps.snapshot(1).y * ps.size + 33;
                }
                """);
        gives(1103, """
                define enum Kind as Slow, Fast end
                define inverted struct Job as let Kind kind; String name; let bool ready; end
                pub fnc main(): int {
                  const mut js = new InvertedArray<Job>();
                  js.push(Job{kind: Kind.Fast, name: "ab", ready: false}); js.push(Kind.Slow, "c", true);
                  js[1].ready = false; js[0].ready = true;
                  val k = js.snapshot(0);
                  return (k.kind == Kind.Fast ? 1000 : 0) + (k.ready ? 100 : 0) + (js[1].ready ? 50 : 0)
                      + (k.name == "ab" ? 3 : 0);
                }
                """);
        // A plain struct of this file may be stored in columns too; a class without a constructor also takes values.
        gives(7, main("define struct S as int x; end", "const mut a = new InvertedArray<S>(); a.push(7); return a[0].x;"));
        gives(9, main("define inverted class C as pub let int x; pub let int y; end",
                "const mut a = new InvertedArray<C>(); a.push(4, 5); return a[0].x + a[0].y;"));
        String s = "define inverted struct S as let x: int; int y; end";
        refused("E_INVERTED_PUSH", main(s, "const mut a = new InvertedArray<S>(); a.push(1, 2, 3); return 0;"));
        refused("E_INVERTED_COLLECTION", main(s, "const a = new Array<S>(); return 0;"));
        refused("E_INVERTED_FIELD", main("define inverted struct S as xs: Array<int>; end", "return 0;"));
        refused("E_INVERTED_FIELD", main(s + " define inverted struct T as s: S; end", "return 0;"));
    }

    private String runFiles(String lib, String main) throws Exception {
        Files.writeString(temp.resolve("lib.atto"), lib);
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, main);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
    }

    @Test void anotherFileSeesOnlyPublicFields() throws Exception {
        String lib = """
                define pub inverted struct Open as pub let x: int; pub y: int; end
                define pub struct Half as pub x: int; hidden: int; end
                impl Open as pub mtd sum(): int { return self.x + self.y; } end
                impl Half as pub mtd sum(): int { return self.x + self.hidden; } end
                pub fnc half(): Half { return Half{x: 1, hidden: 2}; }
                """;
        String open = "import struct Open from \"./lib.atto\";\npub fnc main(): void { ";
        String half = "import struct Half from \"./lib.atto\";\nimport fnc half from \"./lib.atto\";\npub fnc main(): void { ";
        assertEquals("10", runFiles(lib, open + "val o = Open{y: 2, x: 1}; const mut all = new InvertedArray<Open>();"
                + " all.push(take! o); all.push(3, 4); stdio.stdout.write(all[0].sum() + all[1].sum()); }"));
        assertEquals("4", runFiles(lib, half + "val h = half(); stdio.stdout.write(h.x + h.sum()); }"));
        for (String[] each : new String[][] {
                {"E_STRUCT", open + "val o = new Open(1, 2); return; }"},
                {"hidden", half + "val h = Half{x: 1, hidden: 2}; return; }"},
                {"hidden", half + "val h = half(); stdio.stdout.write(h.hidden); }"},
                {"does not match", "import class Open from \"./lib.atto\";\npub fnc main(): void { return; }"},
                {"does not name a class", open + "return; }\nimpl Open as pub mtd f(): int { return 1; } end"}}) {
            String message = String.valueOf(assertThrows(Exception.class, () -> runFiles(lib, each[1]), each[1]).getMessage());
            assertTrue(message.contains(each[0]), each[0] + " expected in: " + message);
        }
    }
}

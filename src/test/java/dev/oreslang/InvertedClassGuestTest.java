package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Ordinary object code over `define inverted class`, whose objects are stored in columns. */
final class InvertedClassGuestTest {
    @TempDir Path temp;

    private static final String PARTICLE = """
            define inverted class Particle as
              pub let int x;
              pub let int v;
              pub val int id;
              constructor(int x, int v, int id) { self.x = x; self.v = v; self.id = id; }
              pub step(mut self)(int dt): void { self.x = self.x + self.v * dt; return; }
              pub energy(): int { return self.v * self.v; }
              pub twice(): int { return self.energy() * 2; }
            end
            """;

    private static String particles(String declarations, String main) {
        return PARTICLE + declarations + "\npub fnc main(): int {\n"
                + "const mut ps = new InvertedArray<Particle>();\n"
                + "ps.push(new Particle(1, 2, 7)); ps.push(new Particle(10, 3, 8));\n" + main + "\n}\n";
    }

    private static void check(String source) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
    }

    private static long run(String source) throws Exception {
        check(source);
        try (Context context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "inverted.atto").build()).asLong();
        }
    }

    private static void gives(long expected, String declarations, String main) throws Exception {
        assertEquals(expected, run(particles(declarations, main)), main);
    }

    private static void refused(String code, String source) {
        String message = String.valueOf(
                assertThrows(IllegalArgumentException.class, () -> check(source), source).getMessage());
        assertTrue(message.contains(code), code + " expected in: " + message);
    }

    @Test void methodsAndFieldsWorkOnStoredRows() throws Exception {
        gives(111_325, "", """
                ps[0].step(5); ps[1].step(1);
                return ps[0].x * 10000 + ps[1].x * 100 + ps[1].twice() + ps[0].id;""");
    }

    @Test void everyLoopFormReachesTheColumns() throws Exception {
        for (String loop : new String[] {"for (borrow! mut p of ps) {", "for (borrow! mut p: Particle in ps) {",
                "for borrow! mut p of ps {", "for (const mut p of ps) {", "for (let mut p of ps) {"}) {
            gives(61, "", loop + " p.step(10); } return ps[0].x + ps[1].x;");
        }
        gives(11, "", "let int sum = 0; for (borrow! p of ps) { set sum <- sum + p.x; } return sum;");
        gives(11, "", "let int sum = 0; for (const p of ps) { set sum <- sum + p.x; } return sum;");
    }

    @Test void rowsAndArraysAreLentToFunctions() throws Exception {
        gives(18_512, """
                fnc push(mut Particle p, int by): void { p.x = p.x + by; p.step(1); return; }
                fnc speed(borrow Particle p): int { return p.v; }
                fnc total(InvertedArray<Particle> ps): int {
                  let int sum = 0; for (const p of ps) { set sum <- sum + p.x; } return sum;
                }
                fnc down(InvertedArray<Particle> ps, int i): int {
                  if (i < 0) { return 0; } fi
                  return ps[i].x + down(ps, i - 1);
                }
                fnc age(mut InvertedArray<Particle> ps): void {
                  for (borrow! mut p of ps) { p.x = p.x + 1; }
                  return;
                }
                fnc grow(mut InvertedArray<Particle> ps): void { ps.push(new Particle(492, 0, 0)); return; }
                """, """
                push(borrow! mut ps[1], 5); grow(borrow! mut ps);
                if (down(ps, 2) != total(ps)) { return 0; } fi
                age(borrow! mut ps); ps[1].x = ps[1].x - 1; ps[0].x = ps[0].x - 1; ps[2].x = ps[2].x - 1;
                return ps[1].x * 1000 + total(ps) + speed(borrow! ps[0]) + ps.size - 4;""");
    }

    @Test void snapshotEraseSetAndPop() throws Exception {
        gives(15_201_131, "", """
                const mut lone = ps.snapshot(0); lone.step(100); ps[0].step(1);
                ps.push(take! lone);
                ps.erase_swap(0);
                ps.set(1, new Particle(15, 1, 1));
                const last = ps.pop();
                const mut few = InvertedArray<Particle>.with_capacity(4); few.push(new Particle(3, 1, 1));
                return last.unwrap().x * 1000000 + ps[0].x * 1000 + ps.size * 100 + few[0].x * 10 + few.length;""");
    }

    @Test void everyColumnTypeKeepsItsValues() throws Exception {
        assertEquals(1, run("""
                define enum Kind as Idle, Busy end
                define interface Priced as price(): int; end
                define inverted class Job implements Priced as
                  pub let Kind kind; pub let String name; pub let float load; pub let bool live; pub val int cost;
                  constructor(Kind kind, String name, float load, bool live, int cost) {
                    self.kind = kind; self.name = name; self.load = load; self.live = live; self.cost = cost;
                  }
                  pub price(): int { return self.cost; }
                end
                pub fnc main(): int {
                  const mut jobs = new InvertedArray<Job>();
                  jobs.push(new Job(Kind.Idle, "a", 1.5, false, 4));
                  jobs.push(new Job(Kind.Busy, "b", 2.5, true, 5));
                  jobs[0].kind = Kind.Busy; jobs[0].name = jobs[0].name + "z";
                  jobs[0].load = jobs[0].load * 2.0; jobs[0].live = true;
                  if (jobs[0].kind == Kind.Busy && jobs[0].name == "az" && jobs[0].load == 3.0
                      && jobs[0].live && jobs[1].name == "b" && jobs[0].price() + jobs[1].price() == 9) {
                    return 1;
                  } fi
                  return 0;
                }
                """));
    }

    @Test void aWritingLoopOverOwnRowsNeedsNoMutSelf() throws Exception {
        String world = PARTICLE + """
                define class World as
                  val mut InvertedArray<Particle> ps = new InvertedArray<Particle>(); pub let int k = 3;
                  pub add(int x): void { self.ps.push(new Particle(x, 1, self.ps.size)); return; }
                  pub scale(): void { for (borrow! mut p of self.ps) { set p.x <- p.x * self.k; set self.k <- self.k + 1; } }
                  pub again(): void { self.scale(); }
                  pub sum(): int { let int sum = 0; for (const p of self.ps) { set sum <- sum + p.x; } return sum; }
                end
                """;
        // 1 * 3 + 2 * 4, then 3 * 5 + 8 * 6
        assertEquals(1163, run(world + """
                pub fnc main(): int {
                  const mut world = new World(); world.add(1); world.add(2); world.scale();
                  const int first = world.sum(); world.again();
                  return first * 100 + world.sum();
                }
                """));
        assertThrows(Exception.class, () -> run(world + """
                fnc change(World world): void { world.again(); }
                pub fnc main(): int { const mut world = new World(); change(world); return 0; }
                """));
    }

    @Test void insertAndRemoveAtKeepTheOrder() throws Exception {
        String point = "define inverted struct Point as let x: int; let y: int; end\n";
        String digits = "let int all = 0; for (const p of ps) { set all <- all * 10 + p.x + p.y - 7; } return all; }";
        var edits = new java.util.LinkedHashMap<String, Integer>();
        edits.put("ps.insert(0, 1, 7); ps.insert(1, 2, 7); ps.insert(0, 3, 7); ps.insert(1, 4, 7);", 3412);
        edits.put("for (let int i = 1; i < 7; i++) { ps.insert(i - 1, i, 7); } ps.remove_at(0); ps.remove_at(2); ps.remove_at(3);", 235);
        edits.put("for (let int i = 1; i < 7; i++) { ps.insert(0, Point { x: i, y: 7 }); } ps.insert(2, ps.snapshot(5));", 6_514_321);
        edits.put("ps.push(1, 7); ps.remove_at(0); ps.insert(0, 2, 7);", 2);
        for (var edit : edits.entrySet())
            assertEquals(edit.getValue().longValue(), run(point + "pub fnc main(): int { const mut ps = new InvertedArray<Point>(); " + edit.getKey() + digits), edit.getKey());
        for (String edit : List.of("insert(3, 1, 7)", "insert(-1, 1, 7)", "remove_at(2)", "remove_at(-1)")) {
            var error = assertThrows(Exception.class, () -> run(point
                    + "pub fnc main(): int { const mut ps = new InvertedArray<Point>(); ps.push(1, 7); ps.push(2, 7); ps." + edit + "; return 1; }"));
            assertTrue(error.getMessage().contains("outside length 2"), error::getMessage);
        }
        refused("E_MUTABILITY", particles("", "const qs = new InvertedArray<Particle>(); qs.remove_at(0); return 0;"));
        refused("E_BORROW", particles("", "for (const p of ps) { ps.insert(0, new Particle(1, 2, 3)); } return 0;"));
    }

    @Test void genericClassesAndObjectsThatOwnArrays() throws Exception {
        assertEquals(1_123, run(PARTICLE + """
                define inverted class Pair<T, U> as
                  pub let T first; pub let U second;
                  constructor(T first, U second) { self.first = first; self.second = second; }
                end
                define class World as
                  val mut InvertedArray<Particle> ps = new InvertedArray<Particle>();
                  pub add(mut self)(int x): void { self.ps.push(new Particle(x, 1, self.ps.size)); return; }
                  pub tick(mut self)(): void { for (borrow! mut p of self.ps) { p.step(10); } return; }
                  pub sum(): int { let int sum = 0; for (const p of self.ps) { set sum <- sum + p.x; } return sum; }
                end
                pub fnc main(): int {
                  const mut world = new World(); world.add(1); world.add(2); world.tick();
                  const mut pairs = new InvertedArray<Pair<int, bool>>();
                  pairs.push(new Pair<int, bool>(1100, true));
                  return pairs[0].first + world.sum();
                }
                """));
    }

    /** The answer may not depend on the storage: the same program with ordinary objects. */
    @Test void columnsGiveTheSameAnswerAsObjects() throws Exception {
        String source = particles("""
                fnc mix(int turns): int {
                  let int hash = 7;
                  const mut ps = new InvertedArray<Particle>();
                  for (let int i = 0; i < turns; set i <- i + 1) {
                    ps.push(new Particle(hash, i, i));
                    for (const mut p of ps) { p.step(1); }
                    if (ps.size > 20) { ps[3] = new Particle(i, 2, i); ps.pop(); ps.pop(); } fi
                    let int sum = 0;
                    for (const p of ps) { set sum <- sum + p.x * p.id + p.twice(); }
                    set hash <- Integer.mod(hash * 31 + sum, 1000003);
                  }
                  return hash;
                }
                """, "return mix(200) * 1000 + ps.size;");
        long objects = run(source.replace("define inverted class", "define class").replace("InvertedArray", "Array"));
        assertEquals(objects, run(source));
    }

    @Test void anOrdinaryClassMayBeStoredInColumns() throws Exception {
        assertEquals(1, run(particles("", "return ps[0].x;").replace("define inverted class", "define class")));
    }

    @Test void aModuleMayDeclareAndUseOne() throws Exception {
        assertEquals(11, run("""
                define module physics as
                  pub define inverted class Ball as
                    pub let int x;
                    constructor(int x) { self.x = x; }
                    pub up(mut self)(): void { self.x = self.x + 10; return; }
                  end
                  pub fnc go(): int {
                    const mut balls = new InvertedArray<Ball>(); balls.push(new Ball(1));
                    for (borrow! mut b of balls) { b.up(); }
                    return balls[0].x;
                  }
                end
                pub fnc main(): int { return physics.go(); }
                """));
    }

    @Test void oneFieldOfARow() throws Exception {
        gives(91_102, "", """
                val int x = 1; // The field is meant, not this variable.
                ps.set(0, x, 9);
                ps.set(x, v, ps.get(0, x) + ps.get(x, v));
                ps.get(x, v);
                return ps.get(0, x) * 10000 + ps[1].v * 90 + ps.get(1, x) * 2 + ps.get(0, v);""");
        // Each operand runs once.
        gives(21, """
                fnc next(mut Array<int> seen): int { seen.add(1); return seen.size - 1; }
                """, """
                const mut seen = new Array<int>();
                ps.set(next(borrow! mut seen), x, 20);
                return ps.get(0, x) + seen.size;""");
    }

    @Test void oneFieldFollowsTheRulesOfFields() {
        refused("E_INVERTED_FIELD", particles("", "return ps.get(0, 1);"));
        refused("no field nowhere", particles("", "return ps.get(0, nowhere);"));
        refused("id", particles("", "ps.set(0, id, 3); return 1;"));
        refused("StringLiteral", particles("", "ps.set(0, x, \"text\"); return 1;"));
        refused("E_MUTABILITY", particles("fnc f(InvertedArray<Particle> ps): void { ps.set(0, x, 3); return; }", "return 1;"));
        refused("VOID", particles("", "val int a = ps.set(0, x, 3); return a;"));
        refused("secret", "define inverted class Hidden as let int secret; constructor(int n) { self.secret = n; } end "
                + "pub fnc main(): int { const mut hs = new InvertedArray<Hidden>(); hs.push(new Hidden(1)); return hs.get(0, secret); }");
    }

    @Test void aRowNeverLeavesItsArray() {
        refused("E_INVERTED_ESCAPE", particles("", "const p = ps.get(0); return p.x;"));
        refused("E_BORROW", particles(
                "fnc first(InvertedArray<Particle> a): Particle { for (const p of a) { return p; } return new Particle(1, 1, 1); }",
                "return first(ps).x;"));
        refused("E_BORROW", particles("",
                "const mut other = new InvertedArray<Particle>(); for (borrow! mut p of ps) { other.push(take! p); } return 0;"));
        refused("Borrow", particles("",
                "const mut other = new InvertedArray<Particle>(); for (borrow! mut p of ps) { other.push(p); } return 0;"));
        refused("E_MOVE_UNPROVEN", particles("", "const p = take! ps[0]; return p.x;"));
        refused("E_BORROW", particles("fnc keep(Particle p): Particle { return p; }", "return keep(ps[0]).x;"));
    }

    @Test void readOnlyArraysAndFieldsStayReadOnly() {
        refused("E_MUTABILITY", particles("", "const qs = new InvertedArray<Particle>(); qs.push(new Particle(1, 1, 1)); return 0;"));
        refused("E_MUTABILITY", particles("", "const qs = new InvertedArray<Particle>(); qs.erase_swap(0); return 0;"));
        refused("E_MUTABILITY", particles("", "const qs = new InvertedArray<Particle>(); for (borrow! mut p of qs) { p.step(1); } return 0;"));
        refused("E_MUTABILITY", particles("", "for (const p of ps) { p.step(1); } return 0;"));
        refused("immutable", particles("", "ps[0].id = 4; return 0;"));
    }

    @Test void aRowIsNeverShownInPlaceOfAnother() {
        // The loop lends the rows, so they may not be erased or replaced in its body.
        refused("E_BORROW", particles("", "for (borrow! mut p of ps) { ps.erase_swap(0); p.step(1); } return 0;"));
        refused("E_BORROW", particles("", "for (borrow! mut p of ps) { ps[0] = new Particle(5, 5, 5); p.step(1); } return 0;"));
        for (String main : new String[] {"return ps[2].x;", "return ps[0 - 1].x;", "ps[2].x = 4; return 0;",
                "ps.erase_swap(2); return 0;", "const p = ps.snapshot(2); return p.x;",
                "ps.set(2, new Particle(1, 1, 1)); return 0;",
                "const q = InvertedArray<Particle>.with_capacity(0 - 1); return q.size;"}) {
            assertDoesNotThrow(() -> check(particles("", main)), main);
            assertThrows(RuntimeException.class, () -> run(particles("", main)), main);
        }
    }

    @Test void unsupportedLayoutsAreNamed() {
        String main = "\npub fnc main(): int { return 0; }\n";
        refused("E_INVERTED_COLLECTION", PARTICLE + "fnc f(Array<Particle> ps): int { return 1; }" + main);
        refused("E_INVERTED_COLLECTION", PARTICLE + "fnc f(List<Particle> ps): int { return 1; }" + main);
        refused("E_INVERTED_ELEMENT", "fnc f(InvertedArray<int> xs): int { return 1; }" + main);
        refused("E_INVERTED_ELEMENT", "fnc f<T>(InvertedArray<T> xs): int { return 1; }" + main);
        refused("E_INVERTED_FIELD", "define inverted class A as pub val Array<int> xs; end" + main);
        refused("E_INVERTED_FIELD", PARTICLE + "define inverted class A as pub val Particle p; end" + main);
        refused("E_INVERTED_FIELD", "define enum E as Zero, One: int end define inverted class A as pub val E e; end" + main);
        refused("E_INVERTED_FIELD", "define inverted class A as pub get(): int { return 1; } end" + main);
        refused("E_INVERTED_PARENT", PARTICLE + "define class C extends Particle as pub let int z = 1; end" + main);
        refused("E_INVERTED_PARENT", "define class B as pub let int z = 1; end define inverted class C extends B as pub let int y = 1; end" + main);
        refused("E_INVERTED_ACTOR", """
                define actor A as receive(ActorMail<int> mail): void { self.end(); } end
                fnc f(InvertedArray<A> xs): int { return 1; }""" + main);
    }

    private String runFiles(String main) throws Exception {
        Path entry = temp.resolve("main.atto");
        Files.writeString(entry, main);
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(),
                Set.of(), Map.of(), out, err);
        return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
    }

    @Test void anImportedClassMustBeInverted() throws Exception {
        String main = """
                import class Ball from "./ball.atto";
                fnc sum(InvertedArray<Ball> balls): int {
                  let int sum = 0; for (const b of balls) { set sum <- sum + b.x; } return sum;
                }
                pub fnc main(): void {
                  const mut balls = new InvertedArray<Ball>();
                  balls.push(new Ball(1)); balls.push(new Ball(2));
                  for (borrow! mut b of balls) { b.up(); }
                  stdio.stdout.write(sum(balls));
                }
                """;
        String ball = """
                define pub inverted class Ball as
                  pub let int x;
                  pub constructor(int x) { self.x = x; }
                  pub up(mut self)(): void { self.x = self.x + 10; return; }
                end
                """;
        Files.writeString(temp.resolve("ball.atto"), ball);
        assertEquals("23", runFiles(main));
        Files.writeString(temp.resolve("ball.atto"), ball.replace("inverted ", ""));
        Exception refused = assertThrows(Exception.class, () -> runFiles(main));
        assertTrue(String.valueOf(refused.getMessage()).contains("E_INVERTED_ELEMENT"), refused.getMessage());
    }

    @Test void anActorOwnsAnObjectWithColumns() throws Exception {
        String model = """
                define pub module model as
                  pub define inverted class Ball as
                    pub let int x; pub let int v;
                    pub step(mut self)(int dt): void { set self.x <- self.x + self.v * dt; return; }
                  end
                  pub define class World as
                    val mut InvertedArray<Ball> balls = new InvertedArray<Ball>();
                    pub add(mut self)(int count): int {
                      for (let int i = 0; i < count; set i <- i + 1) { self.balls.push(new Ball(i, i + 1)); }
                      return self.balls.size;
                    }
                    pub tick(mut self)(int dt): int {
                      for (borrow! mut b of self.balls) { b.step(dt); }
                      let int sum = 0;
                      for (const b of self.balls) { set sum <- sum + b.x; }
                      return sum;
                    }
                    pub drop_first(mut self)(): int {
                      const first = self.balls.snapshot(0);
                      self.balls.erase_swap(0);
                      return first.x;
                    }
                  end
                end
                """;
        Files.writeString(temp.resolve("model.atto"), model);
        String main = """
                import module model from "./model.atto";
                define serial actor Worker as
                  state { let model.World world; }
                  on_start(): void using state.write {
                    val world = new model.World();
                    self.handle_state(critical-write |s| -> { set s.world <- take! world; });
                  }
                  receive(ActorMail<int> mail): void using state.write {
                    val int dt = mail.value;
                    val count = self.handle_state(critical-write |s| -> s.world.add(4));
                    val sum = self.handle_state(critical-write |s| -> s.world.tick(dt));
                    val first = self.handle_state(critical-write |s| -> s.world.drop_first());
                    self.send(count * 10000 + sum * 10 + first);
                    self.end();
                  }
                end
                pub susp fnc main(): void {
                  val worker = spawn Worker();
                  await worker.get_ready();
                  worker.send(10);
                  stdio.stdout.write((await worker.outputs.next()).value.unwrap().value);
                  await worker.get_done();
                }
                """;
        // 10 + 21 + 32 + 43, and the row with 10 leaves
        assertEquals("41070", runFiles(main));
        for (String[] edit : new String[][] {
                {"pub tick(mut self)", "pub tick()", "critical-write |s| -> s.world.tick", "critical-read |s| -> s.world.tick"},
                {"pub drop_first(mut self)", "pub drop_first()", "critical-write |s| -> s.world.drop", "critical-read |s| -> s.world.drop"}}) {
            Files.writeString(temp.resolve("model.atto"), model.replace(edit[0], edit[1]));
            assertThrows(Exception.class, () -> runFiles(main.replace(edit[2], edit[3])), edit[0]);
        }
    }
}

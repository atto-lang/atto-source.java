package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Arrays in the state of a live actor that gets new code (atto-spec chapter 27,
 * rules 16 to 18): carried by name and type, or whole through a block. The
 * LLVM, Cranelift and .NET compilers have the same cases.
 */
@Timeout(240)
final class AttoActorArrayUpgradeTest {
    private static final String TYPES = """
            define enum Colour as
              Red = 1
              Blue = 2
            end
            define inverted class Item as
              pub let int n;
              pub let Colour colour;
              pub let String name;
              pub let double weight;
              pub let bool seen;
            end
            """;
    private static final String STATE = """
                let Array<int> log = new Array<int>();
                let Array<bool> flags = new Array<bool>();
                let InvertedArray<Item> items = new InvertedArray<Item>();
                let Array<String> names = new Array<String>();
            """;
    private static final String HEADER = "(Array<int> log, Array<bool> flags, InvertedArray<Item> items, Array<String> names)";

    /** Every message adds an item and counts one more of what the code adds; the reply is made of all four arrays. */
    private static String shelf(String state, String blocks, int step) {
        return TYPES + "define serial actor Shelf as\n  state {\n" + state + "  }\n" + blocks + """
                  receive(ActorMail<int> mail): void {
                    const int n = mail.value;
                    const String name = "name " + to_string(n);
                    const Colour colour = n > 1 ? Colour.Blue : Colour.Red;
                    self.handle_state(critical-write |s| -> {
                      s.log.add(n * STEP);
                      s.flags.add(n > 1);
                      s.items.push(n, colour, name, 0.5, false);
                      s.names.add(name);
                      for (let int i = 0; i < s.items.size; i++) { s.items[i].weight = s.items[i].weight + 1; s.items[i].seen = true; }
                    });
                    const int sum = self.handle_state(critical-read |s| -> {
                      let int sum = s.log.size * 1000000;
                      for (let int i = 0; i < s.log.size; i++) { set sum <- sum + s.log[i]; }
                      for (let int i = 0; i < s.flags.size; i++) { if s.flags[i] do set sum <- sum + 1000; fi }
                      for (let int i = 0; i < s.items.size; i++) {
                        if s.items[i].colour eq Colour.Blue do set sum <- sum + 100000; fi
                        if s.items[i].weight > 2 && s.items[i].seen do set sum <- sum + 10000; fi
                        if s.names[i] neq s.items[i].name do set sum <- -2; fi
                      }
                      return sum;
                    });
                    self.send(sum);
                    return;
                  }
                end
                pub fnc main(): void { return; }
                """.replace("STEP", Integer.toString(step));
    }

    private static final String MOVED = """
                let InvertedArray<Item> goods = new InvertedArray<Item>();
                let Array<String> titles = new Array<String>();
                let int extra = 5;
                let double share = 0.25;
                let Array<bool> flags = new Array<bool>();
                let Array<String> notes = new Array<String>();
                let Array<int> history = new Array<int>();
            """;
    private static final String BLOCKS = "  upgrade from " + HEADER + """
             as |old, s| -> {
                s.history = take! old.log;
                s.goods = take! old.items;
                s.titles = copy! old.names;
              }
            """ + "  downgrade to " + HEADER + """
             as |cur, s| -> {
                s.log = take! cur.history;
                s.items = take! cur.goods;
                s.names = take! cur.titles;
                drop! cur.extra; drop! cur.share; drop! cur.notes;
              }
            """;

    private static String moved(String blocks) {
        return shelf(MOVED, blocks, 10).replace("s.log", "s.history").replace("s.items", "s.goods").replace("s.names", "s.titles")
                .replace(blocks.replace("s.log", "s.history").replace("s.items", "s.goods").replace("s.names", "s.titles"), blocks);
    }

    private static ActorRuntime.ActorRef<Object> spawn(AttoActorCohortGuestTest.Host host, ActorRuntime.ActorCodeExecutor code) throws Exception {
        ActorRuntime.ActorRef<Object> ref = host.actors.spawnCodeActor(
                ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, "Shelf");
        host.spawned.add(ref);
        ref.ready().get(30, TimeUnit.SECONDS);
        return ref;
    }

    private static long tell(ActorRuntime.ActorRef<Object> ref, long n) throws Exception {
        ref.send(n);
        return AttoActorCohortGuestTest.nextOutput(ref);
    }

    private static ActorUpgrade.Outcome upgrade(ActorRuntime.ActorRef<Object> ref, ActorRuntime.ActorCodeExecutor to) throws Exception {
        return ref.upgrade(ActorUpgrade.source_checkpoint(to)).get(60, TimeUnit.SECONDS).outcome();
    }

    private static ActorRuntime.ActorRef<Object> started(AttoActorCohortGuestTest.Host host, ActorRuntime.ActorCodeExecutor v1) throws Exception {
        var ref = spawn(host, v1);
        assertEquals(1000001, tell(ref, 1));
        assertEquals(2111003, tell(ref, 2));
        return ref;
    }

    @Test
    void arraysStayWhenTheCodeOrTheOrderOfTheFieldsChanges() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shelf(STATE, "", 1));
            var v2 = host.link("v2.atto", shelf(STATE, "", 10));
            String[] lines = STATE.split("\n");
            var order = host.link("order.atto", shelf("    let Array<int> more = [];\n" + lines[3] + "\n" + lines[2] + "\n"
                    + lines[1] + "\n" + lines[0] + "\n    let int extra = 3;\n", "", 100));
            var ref = started(host, v1);
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(3222033, tell(ref, 3));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, order));
            assertEquals(4333433, tell(ref, 4));
        }
    }

    @Test
    void aBlockMovesArraysAndBack() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shelf(STATE, "", 1));
            var v2 = host.link("v2.atto", moved(BLOCKS));
            var ref = started(host, v1);
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(3222033, tell(ref, 3));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1));
            assertEquals(4333037, tell(ref, 4));
        }
    }

    @Test
    void aBlockEmptiesAnArrayAndAFailedOneKeepsAll() throws Exception {
        String empty = "  upgrade from " + HEADER + """
                 as |old, s| -> {
                    s.history = new Array<int>();
                    s.goods = []; s.titles = new Array<String>(); s.flags = [];
                    drop! old.log; drop! old.items; drop! old.names; drop! old.flags;
                  }
                """;
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shelf(STATE, "", 1));
            var fails = host.link("fails.atto", moved(BLOCKS.replace("s.titles = copy!", "s.extra = Integer.div_trunc(1, 1 - 1);\n    s.titles = copy!")));
            var none = host.link("none.atto", moved(empty));
            var ref = started(host, v1);
            assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, upgrade(ref, fails));
            assertEquals(3222006, tell(ref, 3));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, none));
            assertEquals(1101040, tell(ref, 4), "only the new item");
        }
    }

    /** More than the 1 MiB that a stored checkpoint may have: a live upgrade stays in memory. */
    @Test
    void aLargeArrayMovesWhileItsActorRuns() throws Exception {
        String source = """
                define serial actor Shelf as
                  state { let Array<int> log = new Array<int>(); let int other = 1; }
                  receive(ActorMail<int> mail): void {
                    const int n = mail.value;
                    self.handle_state(critical-write |s| -> { for (let int i = 0; i < n; i++) { s.log.add(i); } });
                    self.send(self.handle_state(critical-read |s| -> s.log.size + s.log[s.log.size - 1]));
                    return;
                  }
                end
                pub fnc main(): void { return; }
                """;
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", source);
            var v2 = host.link("v2.atto", source.replace("let int other = 1;", "let bool open = true; let int other = 1;"));
            var ref = spawn(host, v1);
            assertEquals(299_999, tell(ref, 150_000));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(150_001, tell(ref, 1));
        }
    }

    /** A column more makes another type: no array of the old class fits it. */
    @Test
    void anotherClassOfTheElementsIsAnotherType() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shelf(STATE, "", 1));
            var wider = host.link("wider.atto", shelf(STATE, "", 1).replace("  pub let bool seen;\n", "  pub let bool seen;\n  pub let int added;\n")
                    .replace("0.5, false);", "0.5, false, 0);"));
            var ref = started(host, v1);
            var refused = assertThrows(IllegalArgumentException.class, () -> upgrade(ref, wider));
            assertTrue(refused.getMessage().contains("items"), refused.getMessage());
            assertEquals(3222006, tell(ref, 3));
        }
    }

    @Test
    void blocksThatLoseOrReuseAnArrayAreRefused() {
        Map.of(
                "s.kept = old.a;", "write take! old.a",
                "s.kept = take! old.a; drop! old.a;", "after take!",
                "s.kept = take! old.b; drop! old.a;", "another type",
                "s.kept = new Array<bool>(); drop! old.a; drop! old.b;", "another type",
                "s.total = old.a.size; drop! old.b;", "E_UPGRADE_MIGRATE_IMPURE",
                "s.total = old.a; drop! old.b;", "only carry it whole",
                "s.kept = take! s.kept; drop! old.a; drop! old.b;", "E_UPGRADE_MIGRATE_IMPURE",
                "s.kept = [1]; drop! old.a; drop! old.b;", "E_UPGRADE_MIGRATE_IMPURE",
                "s.kept = take! old.a; s.more = take! old.a; drop! old.b;", "E_UPGRADE_STATE_DUPLICATED",
                "s.total = 1; drop! old.b;", "E_UPGRADE_FIELD_UNDISPOSED").forEach((body, expected) -> refused("", body, expected));
        refused("  on_start(): void { self.handle_state(critical-write |s| -> { s.more.add(1); }); return; }\n",
                "s.kept = take! old.a; drop! old.b;", "E_UPGRADE_FIELD_UNSOURCED");
        refused("", "s.kept = take! old.a; drop! old.b;", null);
    }

    private static void refused(String hook, String body, String expected) {
        String source = """
                define serial actor Shelf as
                  state { let Array<int> kept = new Array<int>(); let Array<int> more = new Array<int>(); let int total = 0; }
                  upgrade from (Array<int> a, Array<bool> b) as |old, s| -> { BODY }
                HOOK  receive(ActorMail<int> mail): void {
                    self.handle_state(critical-write |s| -> { s.total = s.total + mail.value; });
                    return;
                  }
                end
                pub fnc main(): void { return; }
                """.replace("BODY", body).replace("HOOK", hook);
        String problem = null;
        try (var host = new AttoActorCohortGuestTest.Host()) {
            host.link("refused.atto", source);
        } catch (Exception refused) {
            problem = String.valueOf(refused.getMessage());
        }
        if (expected == null) assertNull(problem, body);
        else assertTrue(problem != null && problem.contains(expected), body + "\n" + problem);
    }
}

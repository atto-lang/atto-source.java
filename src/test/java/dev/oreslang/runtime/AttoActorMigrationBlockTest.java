package dev.oreslang.runtime;

import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.OK;
import static dev.oreslang.runtime.deploy.AttoDeployRouteV1.ROLLBACK_UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.nodes.AttoActorStateManifestV1;
import dev.oreslang.nodes.OresEvalRootNode;
import dev.oreslang.runtime.deploy.AttoDeployRouteV1;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@code upgrade from} and {@code downgrade to} blocks on live actors
 * (atto-cbc21 HU02, HU03, HU07, HU08, HU15). The .atto files are the ones the
 * LLVM and Cranelift compilers run.
 */
@Timeout(120)
final class AttoActorMigrationBlockTest {
    private static final Path SHARED = Path.of("src/test/resources/atto-actor-migration");
    private static final String MAIN = "\npub routine main(): void { return; }\n";

    private static String shared(String name) throws IOException {
        return Files.readString(SHARED.resolve(name + ".atto")) + MAIN;
    }

    /** What a shared Counter replies: its total, count and third field in one number. */
    private static long reply(long total, long count, long third) { return total * 1000 + count * 10 + third; }

    private static long tell(ActorRuntime.ActorRef<Object> ref, long amount) throws Exception {
        ref.send(amount);
        return AttoActorCohortGuestTest.nextOutput(ref);
    }

    private static ActorUpgrade.Outcome upgrade(ActorRuntime.ActorRef<Object> ref,
                                                ActorRuntime.ActorCodeExecutor to) throws Exception {
        return ref.upgrade(ActorUpgrade.source_checkpoint(to)).get(30, TimeUnit.SECONDS).outcome();
    }

    private static ActorRuntime.ActorRef<Object> spawn(AttoActorCohortGuestTest.Host host,
                                                       ActorRuntime.ActorCodeExecutor code) throws Exception {
        ActorRuntime.ActorRef<Object> ref = host.actors.spawnCodeActor(
                ActorRuntime.ActorKind.SHARED, IsolatePolicy.developer(), code, "Counter");
        host.spawned.add(ref);
        ref.ready().get(30, TimeUnit.SECONDS);
        return ref;
    }

    private static final long[][] HISTORIES = {{}, {0}, {-7}, {6}, {6, 7}, {20, -7}, {-8, 1}, {1_000_003, -2}, {5, 5, 1}};

    /** A v1 actor that has received {@code history}; its total and count are the model. */
    private static ActorRuntime.ActorRef<Object> started(AttoActorCohortGuestTest.Host host,
            ActorRuntime.ActorCodeExecutor v1, long[] history) throws Exception {
        ActorRuntime.ActorRef<Object> ref = spawn(host, v1);
        long total = 0;
        for (int i = 0; i < history.length; i++) assertEquals(reply(total += history[i], i + 1, 7), tell(ref, history[i]));
        return ref;
    }

    private static long total(long[] history) { return java.util.Arrays.stream(history).sum(); }

    @Test
    void blocksMatchAModelAndGoBack() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shared("v1"));
            var v2 = host.link("v2.atto", shared("v2"));
            for (long[] history : HISTORIES) {
                var ref = started(host, v1, history);
                long total = total(history), count = history.length;
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
                assertEquals(reply(total + 1, count + 1, count == 0 ? 0 : total / count), tell(ref, 1));
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1));
                assertEquals(reply(total + 3, count + 2, 5), tell(ref, 2), "writes made on v2 are kept");
            }
        }
    }

    @Test
    void aFailedBlockKeepsTheOldStateAndCode() throws Exception {
        int failed = 0;
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shared("v1"));
            var v3 = host.link("v3.atto", shared("v3-one-way"));
            for (long[] history : HISTORIES) {
                var ref = started(host, v1, history);
                long total = total(history), count = history.length;
                if (total == 13) {                       // the block divides by zero
                    failed++;
                    assertEquals(ActorUpgrade.Outcome.ROLLED_BACK_MIGRATION_FAILED, upgrade(ref, v3));
                    assertEquals(reply(++total, ++count, 7), tell(ref, 1));
                }
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v3));
                assertEquals(reply(total + 1, count + 1, 1), tell(ref, 1));
                assertThrows(IllegalArgumentException.class,
                        () -> ref.upgrade(ActorUpgrade.source_checkpoint(v1)), "v3 has no way back");
                assertEquals(reply(total + 2, count + 2, 1), tell(ref, 1));
            }
        }
        assertEquals(2, failed);
    }

    @Test
    void aBlockSuppliesWhatOnStartWouldAndSkipsVersions() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shared("v1"));
            var v2 = host.link("v2.atto", shared("v2"));
            var v5 = host.link("v5.atto", shared("v5-on-start"));
            for (long[] history : HISTORIES) {
                long total = total(history), count = history.length;
                var direct = started(host, v1, history);
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(direct, v5));
                assertEquals(reply(total + 1, count + 1, 7), tell(direct, 1), "not on_start's 100");
                var throughV2 = started(host, v1, history);
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(throughV2, v2));
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(throughV2, v5));
                assertEquals(reply(total + 1, count + 1, count == 0 ? 0 : -(total / count)), tell(throughV2, 1));
            }
        }
    }

    /** Retyping needs a block: int to bool, and a String computed from it. */
    @Test
    void aBlockChangesFieldTypesInPlainAndSealedState() throws Exception {
        String receive = """
                  receive(ActorMail<int> mail): void {
                    %s
                    return;
                  }
                end
                """ + MAIN;
        String old = "define serial actor Counter as\n  state { let int level = 0; let String name = \"a\"; }\n\n"
                + receive.formatted("self.handle_state(critical-write |s| -> { s.level = s.level + mail.value; });\n"
                + "    self.send(self.handle_state(critical-read |s| -> s.level));");
        String blocks = """
                  upgrade from (String name, int level) as |old, s| -> {
                    s.level = old.level > 2;
                    s.label = if old.level > 2 then "high" else old.name fi;
                  }

                  downgrade to (int level, String name) as |cur, s| -> {
                    s.level = if cur.level then 100 else 1 fi;
                    s.name = cur.label;
                  }

                """;
        String next = """
                define serial actor Counter as
                  %s

                %s""".formatted("%s", blocks) + receive.formatted("""
                self.send(self.handle_state(critical-read |s| ->
                      if s.level && s.label eq "high" then mail.value + 40
                      elif s.label eq "a" then mail.value + 20 else 0 fi));""");
        String sealed = "state {\n    let bool level: false\n    let String label: \"b\"\n  }";
        for (String state : List.of(sealed, "state { let bool level; let String label = \"b\"; }\n  on_start(): void { self.handle_state(critical-write |s| -> { s.level = false; }); return; }")) {
            try (var host = new AttoActorCohortGuestTest.Host()) {
                var v1 = host.link("v1.atto", old);
                var v2 = host.link("v2.atto", next.formatted(state));
                for (long level : new long[]{1, 3}) {
                    var ref = spawn(host, v1);
                    assertEquals(level, tell(ref, level));
                    assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
                    assertEquals(level > 2 ? 41 : 21, tell(ref, 1));
                    assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1));
                    assertEquals(level > 2 ? 105 : 6, tell(ref, 5));
                }
            }
        }
    }

    /** The enum an actor receives may also be its state. */
    private static final String MAIL_LEVEL = "define enum Level as\n  Low = 1\n  High: int = 2\nend\n";
    private static final String LEVEL_MAIL = """
              receive(ActorMail<Level> mail): void {
                val Level next = mail.value;
                val size = match next over on Level.Low -> 0, on Level.High(by) -> by end;
                self.handle_state(critical-write |s| -> { s.count = s.count + 1; WRITE });
                READ
                self.send(shown);
                return;
              }
            end
            """;
    private static final String SIZE_ACTOR = MAIL_LEVEL + """
            define serial actor Counter receives Level as
              state {
                let int size = 0;
                let int count = 0;
              }

            """ + LEVEL_MAIL.replace("WRITE", "s.size = s.size + size;")
                    .replace("READ", "val shown = self.handle_state(critical-read |s| -> s.count * 1000 + s.size);");
    private static final String MAIL_LEVEL_ACTOR = MAIL_LEVEL + """
            define serial actor Counter receives Level as
              state {
                let Level level = Level.Low;
                let int count = 0;
              }

              upgrade from (int size, int count) as |old, s| -> {
                s.level = if old.size eq 0 then Level.Low else Level.High(old.size * 2) fi;
              }

              downgrade to (int size, int count) as |cur, s| -> {
                s.size = match cur.level over on Level.Low -> 0, on Level.High(by) -> Integer.div_trunc(by, 2) end;
              }

            """ + LEVEL_MAIL.replace("WRITE", "if size > 0 do s.level = next; fi").replace("READ", """
            val count = self.handle_state(critical-read |s| -> s.count * 1000);
                val level = self.handle_state(critical-read |s| -> s.level);
                val shown = count + (match level over on Level.Low -> 0, on Level.High(by) -> by end);""");

    /** Sends {@code Level.Low} for 0 and {@code Level.High(size)} for the rest. */
    private static long tellLevel(ActorRuntime.ActorRef<Object> ref, String unit, long size) throws Exception {
        ref.send(size == 0 ? new NominalEnumValue(unit, "Level", "Low", 1, null)
                : new NominalEnumValue(unit, "Level", "High", 2, size));
        return AttoActorCohortGuestTest.nextOutput(ref);
    }

    @Test
    void blocksBuildAndReadTheEnumAnActorReceives() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", SIZE_ACTOR + MAIN);
            var v2 = host.link("v2.atto", MAIL_LEVEL_ACTOR + MAIN);
            for (long size : new long[]{0, 1, 21, 1_000_003}) {
                var ref = spawn(host, v1);
                assertEquals(1000 + size, tellLevel(ref, "v1.atto", size));
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
                assertEquals(2000 + 2 * size, tellLevel(ref, "v2.atto", 0));
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1));
                assertEquals(3000 + size, tellLevel(ref, "v1.atto", 0), "the way back");
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
                assertEquals(4008, tellLevel(ref, "v2.atto", 8));
            }
        }
    }

    private static final String LEVELS = """
            define enum Unit { Meter, Foot }
            define enum Level { Low, High { by: int, why: String, unit: Unit } }
            """;
    private static final String LEVEL_ACTOR = LEVELS + """
            define serial actor Counter as
              state {
                let int count = 0;
                let Level level = Level.Low;
              }

              receive(ActorMail<int> mail): void {
                val next = Level.High { by: mail.value, why: "up", unit: Unit.Foot };
                self.handle_state(critical-write |s| -> {
                  s.count = s.count + 1;
                  if mail.value > 0 do s.level = next; fi
                });
                val count = self.handle_state(critical-read |s| -> s.count * 1000);
                val level = self.handle_state(critical-read |s| -> s.level);
                val shown = match level over
                  on Level.Low -> 0,
                  on Level.High { by, why, unit } ->
                    by + (match unit over on Unit.Meter -> 100, on Unit.Foot -> 200 end) + (if why eq "up" then 400 else 0 fi)
                end;
                self.send(count + shown);
                return;
              }
            end
            """;
    /** The enum whose cases changed has a new name, and the old one is still declared. */
    private static final String MOOD_ACTOR = LEVELS + """
            define enum Mood { Calm, Loud { by: int }, Odd { level: Level } }
            define serial actor Counter as
              state {
                let Mood mood = Mood.Calm;
                let int count = 0;
              }

              upgrade from (Level level, int count) as |old, s| -> {
                s.mood = match old.level over
                  on Level.Low -> Mood.Calm,
                  on Level.High { by, why, unit } ->
                    if by eq 7 then Mood.Odd { level: Level.High { by: by, why: why, unit: unit } }
                    else Mood.Loud { by: by * 2 } fi
                end;
              }

              downgrade to (Level level, int count) as |cur, s| -> {
                s.level = match cur.mood over
                  on Mood.Calm -> Level.Low,
                  on Mood.Loud { by } -> Level.High { by: Integer.div_trunc(by, 2), why: "back", unit: Unit.Meter },
                  on Mood.Odd { level } -> level
                end;
              }

              receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                val count = self.handle_state(critical-read |s| -> s.count * 1000);
                val mood = self.handle_state(critical-read |s| -> s.mood);
                val shown = match mood over
                  on Mood.Calm -> 0,
                  on Mood.Loud { by } -> by,
                  on Mood.Odd { level } -> 900
                end;
                self.send(count + shown);
                return;
              }
            end
            """;

    @Test
    void aBlockConvertsAnEnumWhoseCasesChanged() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", LEVEL_ACTOR + MAIN);
            var v2 = host.link("v2.atto", MOOD_ACTOR + MAIN);
            for (long[] model : new long[][]{{0, 0, 0, 0}, {21, 621, 42, 121}, {7, 607, 900, 607}}) {
                var ref = spawn(host, v1);
                assertEquals(1000 + model[1], tell(ref, model[0]));
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
                assertEquals(2000 + model[2], tell(ref, 0));
                assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1));
                assertEquals(3000 + model[3], tell(ref, 0));
            }
        }
    }

    /** An enum field is carried to another program while its definition is the same. */
    @Test
    void anUnchangedEnumIsCarriedAndAChangedOneIsNot() throws Exception {
        String more = LEVEL_ACTOR.replace("  let Level level", "  let int extra = 50_000;\n  let Level level")
                .replace("s.count * 1000", "s.extra + s.count * 1000");
        String inPlace = LEVEL_ACTOR.replace("{ Meter, Foot }", "{ Meter, Yard, Foot }")
                .replace("on Unit.Meter -> 100,", "on Unit.Meter -> 100, on Unit.Yard -> 300,");
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", LEVEL_ACTOR + MAIN);
            var v2 = host.link("v2.atto", more + MAIN);
            var changed = host.link("v3.atto", inPlace + MAIN);
            var ref = spawn(host, v1);
            assertEquals(1603, tell(ref, 3));
            assertThrows(IllegalArgumentException.class, () -> ref.upgrade(ActorUpgrade.source_checkpoint(changed)));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(52_603, tell(ref, 0));
        }
        assertEquals(List.of(), AttoActorStateManifestV1.refusals(manifest(LEVEL_ACTOR), identitiesOf(more)));
        assertEquals(List.of(), AttoActorStateManifestV1.refusals(manifest(LEVEL_ACTOR), identitiesOf(MOOD_ACTOR)));
        List<String> refusals = AttoActorStateManifestV1.refusals(manifest(LEVEL_ACTOR), identitiesOf(inPlace));
        assertEquals(1, refusals.size(), refusals::toString);
        assertTrue(refusals.getFirst().startsWith("E_UPGRADE_MIGRATE_MISSING: actor Counter: field 'level' changed type"),
                refusals::toString);
    }

    @Test
    void blocksRefuseWhatIsNotAnEnumValue() {
        String block = "upgrade from (Level level, int count) as |old, s| -> {";
        assertTrue(MOOD_ACTOR.contains(block));
        String helper = "define class Box as\n  pub static fnc make(int by): Mood { return Mood.Calm; }\n"
                + "  pub static susp fnc later(int by): Mood { return Mood.Calm; }\nend\n";
        for (String[] bad : new String[][]{
                {"s.mood = Box.make(old.count); drop! old.level; }", "E_UPGRADE_MIGRATE_IMPURE"},
                {"s.mood = match old.level over on Level.Low -> Mood.Calm end; }", "Level"},
                {"s.mood = match old.level over on _ -> Box.make(1) end; }", "E_UPGRADE_MIGRATE_IMPURE"},
                {"s.mood = match old.level over on _ -> s.mood end; }", "E_UPGRADE_MIGRATE_IMPURE"},
                // A block runs between two turns, so nothing in it may wait.
                {"s.mood = await Box.later(old.count); drop! old.level; }", "E_UPGRADE_MIGRATE_IMPURE"},
                {"s.mood = match old.level over on _ -> await Box.later(1) end; }", "E_UPGRADE_MIGRATE_IMPURE"},
                {"await sleep(1ms); drop! old.level; }", "E_UPGRADE_MIGRATE_IMPURE"},
                {"s.mood = old.level; }", "migration of actor field 'mood'"},
                {"drop! old.level; }", "E_UPGRADE_FIELD_UNSOURCED"},
        }) {
            String source = helper + MOOD_ACTOR.replaceFirst("(?s)\\Q" + block + "\\E.*?\n  }\n",
                    java.util.regex.Matcher.quoteReplacement(block + bad[0] + "\n"));
            refused(source, bad[1]);
        }
        refused(MOOD_ACTOR.replace("|old, s|", "|Level, s|").replace("old.level", "Level.level"), "names of their own");
        refused(MOOD_ACTOR.replace(block, block.replace("Level level", "Box level")) + "define class Box as\nend\n", "");
        refused(MOOD_ACTOR.replace(block, block.replace("Level level", "List<int> level")), "int, bool, String, an enum or ActorRef<Name>");
    }

    /** An enum of the file must hold plain data. A class of the file may be used like an imported one. */
    @Test
    void anActorUsesPlainEnumsAndClassesOfItsFile() {
        String actor = "define %s Keeper as\n  state { let %s held = %s; }\n  receive(ActorMail<int> mail): void { return; }\nend\n";
        String isolated = "cannot use same-file";
        refused("define enum Kept as\n  None = 1\n  Some: List<int> = 2\nend\n"
                + actor.formatted("actor", "Kept", "Kept.None"), isolated);
        refused("define class Box as\nend\ndefine enum Kept as\n  None = 1\n  Some: Box = 2\nend\n"
                + actor.formatted("actor", "Kept", "Kept.None"), isolated);
        OresCompiler.parseAndTypeCheck("define class Box as\nend\n" + actor.formatted("actor", "Box", "new Box()") + MAIN);
        for (String kind : new String[]{"actor", "untrusted actor"})
            OresCompiler.parseAndTypeCheck("define enum Kept { None }\n" + actor.formatted(kind, "Kept", "Kept.None") + MAIN);
    }

    /** Each layer names the one below twice, so expanding them would take 2^60 steps. */
    @Test
    @Timeout(20)
    void layersOfEnumsAreReadOnce() {
        StringBuilder layers = new StringBuilder("define enum E0 { Leaf }\n");
        for (int i = 1; i <= 60; i++) {
            layers.append("define enum E%d { Leaf, Two { a: E%d, b: E%d } }\n".formatted(i, i - 1, i - 1));
        }
        String actor = """
                define actor Keeper as
                  state { let E60 held = E60.Leaf; }
                  receive(ActorMail<int> mail): void {
                    val held = self.handle_state(critical-read |s| -> s.held);
                    val shown = match held over on E60.Leaf -> 0, on E60.Two { a, b } -> 1 end;
                    self.send(shown);
                    return;
                  }
                end
                """;
        String changed = layers.toString().replace("define enum E0 { Leaf }", "define enum E0 { Leaf, More }");
        assertEquals(List.of(), AttoActorStateManifestV1.refusals(manifest(layers + actor), identitiesOf(layers + actor)));
        assertEquals(1, AttoActorStateManifestV1.refusals(manifest(layers + actor), identitiesOf(changed + actor)).size(),
                "a change in the lowest layer is seen at the top");
    }

    private static final String LOG = """
            define serial actor Log as
              state { let int total = 0; }
              receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.total = s.total + mail.value; });
                self.send(self.handle_state(critical-read |s| -> s.total));
                return;
              }
            end
            """;
    /** Starts its own logger, and reports the running total that this logger answers. */
    static final String LOGS_TO = LOG + """
            define serial actor Counter as
              state {
                let ActorRef<Log> log;
                let int count = 0;
              }

              on_start(): void {
                val made = spawn Log();
                self.handle_state(critical-write |s| -> { s.log = made; });
              }

              async receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                val log = self.handle_state(critical-read |s| -> s.log);
                log.send(mail.value * 1);
                val answer = (await log.outputs.next()).value.unwrap();
                self.send(answer.value);
                return;
              }
            end
            """;
    private static final String TARGETS = LOGS_TO.replace("  let ActorRef<Log> log;\n", "  let ActorRef<Log> target;\n  let ActorRef<Log> spare;\n")
            .replace("s.log = made;", "s.target = made; s.spare = made;").replace("s.log", "s.target").replace("mail.value * 1)", "mail.value * 100)")
            .replace("  on_start(): void", """
              upgrade from (ActorRef<Log> log, int count) as |old, s| -> {
                s.target = old.log;
                s.spare = old.log;
              }

              downgrade to (ActorRef<Log> log, int count) as |cur, s| -> {
                s.log = cur.spare;
                drop! cur.target;
              }

              on_start(): void""".indent(2).stripTrailing());

    /**
     * The logger's total goes on across every switch. An upgrade does not run
     * on_start, and another logger would start from zero.
     */
    @Test
    void anActorReferenceSurvivesTheUpgradeAndTheWayBack() throws Exception {
        String more = LOGS_TO.replace("  let int count = 0;\n", "  let int count = 0;\n  let int extra = 5;\n")
                .replace("mail.value * 1)", "mail.value * 1000)");
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", LOGS_TO + MAIN);
            var v2 = host.link("v2.atto", TARGETS + MAIN);
            var v3 = host.link("v3.atto", more + MAIN);
            var ref = spawn(host, v1);
            assertEquals(2, tell(ref, 2));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(302, tell(ref, 3));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1));
            assertEquals(306, tell(ref, 4));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v3));
            assertEquals(5306, tell(ref, 5));
        }
    }

    /** The same counter, which keeps the reference in an enum of its file (atto-spec S-73). */
    static final String LINKS_TO = LOG + """
            define enum Link { Nobody, Peer { to: ActorRef<Log>, by: int } }
            define enum Route { None, Via { link: Link } }
            define serial actor Counter as
              state {
                let Link link = Link.Nobody;
                let int count = 0;
              }

              on_start(): void {
                val made = spawn Log();
                val link = Link.Peer { to: made, by: 1 };
                self.handle_state(critical-write |s| -> { s.link = link; });
              }

              async receive(ActorMail<int> mail): void {
                self.handle_state(critical-write |s| -> { s.count = s.count + 1; });
                val link = self.handle_state(critical-read |s| -> s.link);
                do match link over
                  on Link.Peer { to, by } -> {
                    to.send(mail.value * by);
                    val answer = (await to.outputs.next()).value.unwrap();
                    self.send(answer.value);
                  }
                  on Link.Nobody -> { self.send(-1); }
                end
                return;
              }
            end
            """;
    private static final String ROUTES_TO = LINKS_TO
            .replace("  let Link link = Link.Nobody;\n", "  let Route route = Route.None;\n")
            .replace("val link = Link.Peer { to: made, by: 1 };", "val route = Route.Via { link: Link.Peer { to: made, by: 1 } };")
            .replace("s.link = link;", "s.route = route;")
            .replace("val link = self.handle_state(critical-read |s| -> s.link);",
                    "val route = self.handle_state(critical-read |s| -> s.route);\n"
                            + "    val link = match route over on Route.Via { link } -> link, on Route.None -> Link.Nobody end;")
            .replace("  on_start(): void", """
              upgrade from (Link link, int count) as |old, s| -> {
                s.route = match old.link over
                  on Link.Peer { to, by } -> Route.Via { link: Link.Peer { to: to, by: 100 } },
                  on Link.Nobody -> Route.None
                end;
              }

              downgrade to (Link link, int count) as |cur, s| -> {
                s.link = match cur.route over
                  on Route.Via { link } -> link,
                  on Route.None -> Link.Nobody
                end;
              }

              on_start(): void""".indent(2).stripTrailing());

    @Test
    void anActorReferenceInAnEnumSurvivesTheUpgradeAndTheWayBack() throws Exception {
        String more = LINKS_TO.replace("  let int count = 0;\n", "  let int count = 0;\n  let int extra = 5;\n")
                .replace("mail.value * by)", "mail.value * 1000)");
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", LINKS_TO + MAIN);
            var v2 = host.link("v2.atto", ROUTES_TO + MAIN);
            var v3 = host.link("v3.atto", more + MAIN);
            var ref = spawn(host, v1);
            assertEquals(2, tell(ref, 2));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v2));
            assertEquals(302, tell(ref, 3));
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v1));
            assertEquals(702, tell(ref, 4), "the enum came back with the factor that the block set");
            assertEquals(ActorUpgrade.Outcome.COMMITTED, upgrade(ref, v3));
            assertEquals(5702, tell(ref, 5));
        }
        String audit = "define actor Audit as\n  receive(ActorMail<int> mail): void { self.send(1); return; }\nend\n";
        List<String> refusals = AttoActorStateManifestV1.refusals(manifest(audit + LINKS_TO),
                identitiesOf(audit + LINKS_TO.replace("ActorRef<Log>", "ActorRef<Audit>").replace("spawn Log()", "spawn Audit()")));
        assertTrue(refusals.stream().anyMatch(line -> line.contains("field 'link' changed type")), refusals::toString);
        refused(ROUTES_TO.replace("Link.Peer { to: to, by: 100 }", "Link.Peer { to: spawn Log(), by: 100 }"), "E_UPGRADE_MIGRATE_IMPURE");
    }

    @Test
    void blocksRefuseAReferenceToSomethingElse() {
        String upgrade = "s.target = old.log;";
        assertTrue(TARGETS.contains(upgrade));
        String audit = "define actor Audit as\n  receive(ActorMail<int> mail): void { self.send(1); return; }\nend\ndefine class Box as\nend\n";
        OresCompiler.parseAndTypeCheck(audit + TARGETS + MAIN);
        refused(audit + TARGETS.replace("from (ActorRef<Log> log", "from (ActorRef<Audit> log"), "migration of actor field");
        refused(audit + TARGETS.replace("from (ActorRef<Log> log", "from (ActorRef<Box> log"), "'Box' is not an actor");
        refused(audit + TARGETS.replace("from (ActorRef<Log> log", "from (ActorRef<Missing> log"), "'Missing' is not an actor");
        refused(audit + TARGETS.replace(upgrade, "s.target = spawn Log();"), "E_UPGRADE_MIGRATE_IMPURE");
        refused(audit + TARGETS.replace(upgrade, "s.target = old.count;"), "migration of actor field 'target'");
        refused(audit + TARGETS.replace(upgrade, ""), "E_UPGRADE_FIELD_UNSOURCED");
        refused(audit + TARGETS.replace("    drop! cur.target;\n", ""), "E_UPGRADE_FIELD_UNDISPOSED");
        String renamed = LOGS_TO.replace("ActorRef<Log>", "ActorRef<Audit>").replace("spawn Log()", "spawn Audit()").replace(LOG, LOG + audit);
        List<String> refusals = AttoActorStateManifestV1.refusals(manifest(LOGS_TO), identitiesOf(renamed));
        assertTrue(refusals.stream().anyMatch(line -> line.contains("field 'log' changed type")), refusals::toString);
    }

    private static void refused(String source, String expected) {
        RuntimeException refused = assertThrows(RuntimeException.class,
                () -> OresCompiler.parseAndTypeCheck(source + MAIN), source);
        assertTrue(String.valueOf(refused.getMessage()).contains(expected), expected + ": " + refused.getMessage());
    }

    private static Map<String, AttoActorStateManifestV1.Actor> manifest(String source) {
        return AttoActorStateManifestV1.parse(AttoActorStateManifestV1.render(identitiesOf(source)));
    }

    private static Map<String, ActorRuntime.SourceUpgradeIdentity> identitiesOf(String source) {
        return OresEvalRootNode.actorUpgradeIdentities(
                OresCompiler.parseAndTypeCheck(source + MAIN), "enum.atto", false);
    }

    /** HU15: with a way back, a schema change may take part of the traffic and return. */
    @Test
    void aReversibleSchemaChangeCanBeAPartialCanary() throws Exception {
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shared("v1"));
            var v2 = host.link("v2.atto", shared("v2"));
            var v3 = host.link("v3.atto", shared("v3-one-way"));
            var cohort = host.open(v1);
            Map<Long, Long> totals = new TreeMap<>();
            for (long key = 0; key < 60; key++) {
                assertEquals(reply(key, 1, 7), tell(host.add(cohort, key), key));
                totals.put(key, key);
            }
            List<Long> keys = new ArrayList<>(totals.keySet());

            assertEquals(OK, cohort.stage(v3));
            assertEquals(ROLLBACK_UNAVAILABLE, cohort.setTraffic(3000, cohort.routingEpoch()));
            assertEquals(OK, cohort.abort(cohort.routingEpoch()));

            assertEquals(OK, cohort.stage(v2));
            assertEquals(OK, cohort.setTraffic(3000, cohort.routingEpoch()));
            int moved = AttoActorCohortGuestTest.assertAssignment(host, cohort, keys, 3000, v1, v2);
            assertTrue(moved > 0 && moved < keys.size(), moved + " moved");
            for (long key : keys) {
                var member = cohort.member(key);
                assertEquals(reply(key + 1, 2, member.onCandidate() ? key : 7), tell(member.ref(), 1));
            }
            var onCandidate = keys.stream().filter(key -> cohort.member(key).onCandidate()).toList();
            assertEquals(OK, cohort.setTraffic(0, cohort.routingEpoch()));
            assertEquals(0, AttoActorCohortGuestTest.assertAssignment(host, cohort, keys, 0, v1, v2));
            for (long key : keys) {
                assertEquals(reply(key + 2, 3, onCandidate.contains(key) ? 5 : 7),
                        tell(cohort.member(key).ref(), 1), "writes made on v2 are kept");
            }
        }
    }

    @Test
    void theCanaryControllerRollsAReversibleSchemaChangeBack() throws Exception {
        // v2 again, but every message fails.
        String crashing = shared("v2").replace("self.send(",
                "self.send(Integer.div_trunc(1, mail.value - mail.value) + ");
        assertNotEquals(shared("v2"), crashing);
        try (var host = new AttoActorCohortGuestTest.Host()) {
            var v1 = host.link("v1.atto", shared("v1"));
            var bad = host.link("bad.atto", crashing);
            var cohort = host.open(v1);
            List<Long> keys = new ArrayList<>();
            for (long key = 0; key < 20; key++) {
                keys.add(key);
                tell(host.add(cohort, key), key);
            }
            assertEquals(OK, cohort.stage(bad));
            assertEquals(OK, cohort.startCanary(new AttoActorCohortV1.CanaryPolicy(List.of(5000, 10_000), 1, 100, 0, null),
                    0, cohort.routingEpoch()).status());
            AttoActorCohortGuestTest.await("canary adopted", cohort::converged);
            long victim = keys.stream().filter(key -> cohort.member(key).onCandidate()).findFirst().orElseThrow();
            var dead = cohort.member(victim).ref();
            dead.send(1L);
            assertTrue(dead.awaitTermination(30, TimeUnit.SECONDS));
            long[] now = {1};
            AttoActorCohortGuestTest.await("rolled back", () -> {
                return cohort.tickCanary(now[0]++).phase() == AttoActorCohortV1.CanaryPhase.ROLLED_BACK;
            });
            for (long key : keys) {
                if (key == victim) continue;
                assertFalse(cohort.member(key).onCandidate());
                long third = AttoDeployRouteV1.bucket(AttoActorCohortGuestTest.SALT, key) < 5000 ? 5 : 7;
                assertEquals(reply(key + 1, 2, third), tell(cohort.member(key).ref(), 1));
            }
        }
    }

    @Test
    void refusedBlocksGiveTheSharedDiagnostics() throws Exception {
        List<String> problems = new ArrayList<>();
        int files = 0;
        try (var paths = Files.list(SHARED.resolve("refused"))) {
            for (Path path : paths.sorted().toList()) {
                String source = Files.readString(path);
                if (path.endsWith("other-type.atto")) {  // the native compilers have only int state; Java also bool
                    OresCompiler.parseAndTypeCheck(source + MAIN);
                    continue;
                }
                String expected = source.lines().findFirst().orElseThrow().replaceFirst("^// expect: ", "");
                files++;
                try {
                    OresCompiler.parseAndTypeCheck(source + MAIN);
                    problems.add(path.getFileName() + " compiled");
                } catch (RuntimeException refused) {
                    if (!String.valueOf(refused.getMessage()).contains(expected)) {
                        problems.add(path.getFileName() + ": " + refused.getMessage());
                    }
                }
            }
        }
        assertEquals(18, files);
        assertEquals(List.of(), problems);
    }

    @Test
    void theCompileTimeCheckFollowsTheBlocks() throws Exception {
        for (String[] pair : new String[][]{{"v1", "v2"}, {"v1", "v3-one-way"}, {"v1", "v5-on-start"}, {"v2", "v5-on-start"}}) {
            assertEquals(List.of(), refusals(pair[0], pair[1]), String.join(" -> ", pair));
        }
        for (String[] pair : new String[][]{{"v2", "v3-one-way"}, {"v3-one-way", "v2"}, {"v5-on-start", "v2"}}) {
            List<String> refusals = refusals(pair[0], pair[1]);
            assertFalse(refusals.isEmpty(), String.join(" -> ", pair));
            assertTrue(refusals.getFirst().startsWith("E_UPGRADE_MIGRATE_MISSING: ") && refusals.getFirst()
                    .endsWith("no 'upgrade from' block names exactly the previous fields"), refusals::toString);
        }
    }

    private static List<String> refusals(String from, String to) throws IOException {
        return AttoActorStateManifestV1.refusals(
                AttoActorStateManifestV1.parse(AttoActorStateManifestV1.render(identities(from))), identities(to));
    }

    private static Map<String, ActorRuntime.SourceUpgradeIdentity> identities(String name) throws IOException {
        return OresEvalRootNode.actorUpgradeIdentities(
                OresCompiler.parseAndTypeCheck(shared(name)), name + ".atto", false);
    }
}

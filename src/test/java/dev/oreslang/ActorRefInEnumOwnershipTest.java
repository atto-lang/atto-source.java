package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * An enum that holds an ActorRef is owned like its payload: a reference is a
 * handle that may be copied, so the enum may be copied too, unless another
 * payload owns something. Every rule for a plain ActorRef also holds inside
 * the enum.
 */
final class ActorRefInEnumOwnershipTest {
    private static final String TYPES = """
            define actor Log as
              receive(ActorMail<int> mail): void { return; }
            end
            define class Box as
              pub let int n = 0;
            end
            define enum Link { Nobody, Peer { to: ActorRef<Log>, name: String } }
            define enum Route { None, Via { link: Link } }
            define enum Mixed { None, Peer { to: ActorRef<Log>, items: List<int> } }
            define enum Plain { None, Some { n: int } }
            fnc look(Link l): int { return 1; }
            fnc look_ref(ActorRef<Log> l): int { return 1; }
            fnc look_mixed(Mixed m): int { return 1; }
            fnc look_list(List<int> l): int { return 1; }
            fnc look_some(Option<Link> l): int { return 1; }
            fnc look_all(List<Link> l): int { return 1; }
            fnc look_routes(List<Route> l): int { return 1; }
            fnc look_plains(List<Plain> l): int { return 1; }
            fnc eat(rebind Link l): int { return 1; }
            fnc eat_ref(rebind ActorRef<Log> l): int { return 1; }
            fnc eat_mixed(rebind Mixed m): int { return 1; }
            fnc eat_list(rebind List<int> l): int { return 1; }
            """;
    private static final String LINK = "val a = Link.Peer { to: log, name: \"x\" }; ";
    private static final String MIXED = "val a = Mixed.Peer { to: log, items: [1] }; ";

    private static String main(String body) {
        return TYPES + "pub susp fnc main(): int {\n  val log = await spawn Log();\n  "
                + body.replace("LINK", LINK).replace("MIXED", MIXED) + "\n  return 0;\n}\n";
    }

    private static void refused(String source, String expected) {
        RuntimeException refused = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(source), source);
        assertTrue(String.valueOf(refused.getMessage()).contains(expected), expected + ": " + refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "LINK val b = a; return look(a) + look(b) + look_ref(log);",
        "LINK val b = a; val n = eat(take! b); return look(a);",
        "LINK val all = [a, a]; return look(a);",
        "LINK do match a over on Link.Peer { to, name } -> { to.send(1); } on _ -> { } end return look(a);",
        // The binding is a copy of the handle, so it outlives the enum.
        "LINK do match a over on Link.Peer { to, name } -> { val n = eat(take! a); to.send(n); } on _ -> { } end",
        "MIXED do match a over on Mixed.Peer { to } -> { val n = eat_mixed(take! a); to.send(n); } on _ -> { } end",
        "val a = Route.Via { link: Link.Peer { to: log, name: \"x\" } }; val b = match a over on Route.Via { link } -> link, on _ -> Link.Nobody end; return look(b);",
        "val a = if 1 == 1 then Link.Peer { to: log, name: \"x\" } else Link.Nobody fi; do match a over on Link.Peer { to } -> { to.send(1); } on _ -> { } end"})
    void aReferenceInsideAnEnumIsCopied(String body) {
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(main(body)), body);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "val a = log; val n = eat_ref(take! a); return look_ref(a); | E_MOVED",
        "LINK val n = eat(take! a); return look(a); | E_MOVED",
        "LINK if 1 == 1 do val n = eat(take! a); fi return look(a); | E_MOVED",
        "val a = if 1 == 1 then Link.Peer { to: log, name: \"x\" } else Link.Nobody fi; val n = eat(take! a); return look(a); | E_MOVED",
        // One payload with an owner makes the whole enum an owner.
        "MIXED val n = eat_mixed(take! a); return look_mixed(a); | E_MOVED",
        "MIXED val b = a; val n = eat_mixed(take! b); return look_mixed(a); | E_MOVED",
        "MIXED val all = [take! a, take! a]; | E_MOVED",
        "MIXED let i = 0; while i < 2 do val n = eat_mixed(take! a); set i <- i + 1; done | E_MOVED",
        "val items = [1]; val a = Mixed.Peer { to: log, items: take! items }; return look_list(items); | E_MOVED",
        "MIXED val b = copy! a; | E_COPY",
        "MIXED do match a over on Mixed.Peer { to, items } -> { val n = eat_list(take! items); } on _ -> { } end | cannot take 'items' from a match that only reads 'a'",
        "let a = Link.Peer { to: log, name: \"x\" }; val r = borrow! a; set a <- Link.Nobody; return look(r); | E_BORROW",
        // Nothing but spawn makes a reference, and it keeps its actor type.
        "val a = Link.Peer { to: 5, name: \"x\" }; | field 'to' of Link.Peer has type INT",
        "val a = Link.Peer { to: new ActorRef<Log>(), name: \"x\" }; | E_ACTOR_REF_FORGED",
        "LINK do match a over on Link.Peer { to, name } -> { to.send(name); } on _ -> { } end | mailbox value",
        "LINK return await thread.create(look, a).run().join(); | E_THREAD"})
    void ownersAndLoansAreStillChecked(String body, String expected) {
        refused(main(body), expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Option<T> | look_some", "List<T> | look_all", "List<T> | look_routes"})
    void aValueOfUnknownTypeIsNotAnEnumWithAReference(String type, String use) {
        refused(TYPES + "fnc forge<T>(" + type + " x): int { return " + use + "(x); }\n", "argument 1");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                TYPES + "fnc count<T>(" + type + " x): int { return 1; }\nfnc plain<T>(List<T> x): int { return look_plains(x); }\n"));
    }

    /** Mail and arguments of init take the same enums as state, so they need the same proof. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "fnc forge<T>(T x, ActorRef<Desk> to): void { to.send(x); } | mailbox value",
        "susp fnc forge<T>(T x): void { val d = await spawn Started(x); } | task-safe data",
        "fnc forge(Mixed x, ActorRef<Desk> to): void { to.send(x); } | mailbox value",
        "susp fnc forge(): void { val Mixed x = Mixed.None; val d = await spawn Started(x); } | actor init argument",
        "define enum Twin { Nobody, Peer { to: ActorRef<Log>, name: String } } fnc swap(Twin x, ActorRef<Desk> to): void { to.send(x); } | mailbox value",
        "define enum Twin { Nobody, Peer { to: ActorRef<Log>, name: String } } susp fnc swap(): void { val d = await spawn Started(Twin.Nobody); } | actor init argument",
        "fnc pass(Link x, ActorRef<Desk> to): int { to.send(x); return look(x); } | ",
        "susp fnc pass(): int { val Link x = Link.Nobody; val d = await spawn Started(x); return look(x); } | ",
        "fnc pass(Link x, ActorRef<Desk> to): int { to.send(take! x); return look(x); } | E_MOVED"})
    void mailAndInitNeedAProvenEnum(String use, String expected) {
        String source = TYPES + """
                define actor Desk as
                  receive(ActorMail<Link> mail): void { return; }
                end
                define actor Started as
                  state { let Link held = Link.Nobody; }
                  init(Link first): void using state.write { self.handle_state(critical-write |s| -> { s.held = first; }); }
                  receive(ActorMail<int> mail): void { return; }
                end
                """ + use + "\n";
        if (expected == null) assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        else refused(source, expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "Link | Link.Nobody | actor | ",
        "Route | Route.None | actor | ",
        "Link | Link.Nobody | untrusted actor | cannot use same-file nominal enum 'Link'",
        "Mixed | Mixed.None | actor | cannot use same-file nominal enum 'Mixed'",
        "Bad | Bad.None | actor | cannot use same-file nominal enum 'Bad'",
        "Lent | Lent.None | actor | cannot use same-file nominal enum 'Lent'"})
    void anActorKeepsOnlyEnumsOfDataAndReferences(String type, String value, String kind, String expected) {
        String source = TYPES + "define enum Bad { None, Peer { to: ActorRef<Box> } }\n"
                + "define enum Lent { None, Peer { to: borrow ActorRef<Log> } }\ndefine " + kind + """
                 Hub as
                  state { let %s held = %s; }
                  receive(ActorMail<int> mail): void {
                    val a = self.handle_state(critical-read |s| -> s.held);
                    self.handle_state(critical-write |s| -> { s.held = a; });
                    return;
                  }
                end
                pub routine main(): void { return; }
                """.formatted(type, value);
        if (expected == null) assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(source));
        else refused(source, expected);
    }
}

package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A method declared {@code : this} gives back the object it was called on, not merely
 * an object of the same type ({@code : self}). See docs/RECEIVER_RETURNS.md.
 */
class ReceiverReturnGuestTest {
    private static final String COUNTER = """
            define class C as
              pub let int v;
              pub mtd same(): this { return self; }
              pub mtd add(int by, int times? = 1): this { self.v = self.v + by * times; return self; }
              pub mtd like(): self { return self; }
            end
            fnc look(C c): int { return c.v; }
            fnc keep(rebind C c): int { return c.v; }
            """;

    private static void check(String source) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
    }

    private static long run(String source) throws Exception {
        check(source);
        try (Context context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
            return context.eval(Source.newBuilder("ores", source, "receiver.ores").build()).asLong();
        }
    }

    private static long main(String body) throws Exception {
        return run(COUNTER + "pub fnc main(): int { " + body + " }");
    }

    private static void refused(String source, String reason) {
        String message = assertThrows(IllegalArgumentException.class, () -> check(source)).getMessage();
        assertTrue(message.contains(reason), message);
    }

    private static void refusedMain(String body, String reason) {
        refused(COUNTER + "pub fnc main(): int { " + body + " }", reason);
    }

    private static String method(String declaration) {
        return "define class C as pub let int v; pub mtd same(): this { return self; } "
                + "pub mtd like(): self { return self; } " + declaration + " end\n"
                + "pub fnc main(): int { return 1; }";
    }

    @Test
    void everyCallInAChainWorksOnTheSameObject() throws Exception {
        assertEquals(7, main("const mut c = new C(4); c.add(1).add(2); return c.v;"));
        assertEquals(10, main("const mut c = new C(4); return c.add(1).add(2).same().add(3).v;"));
        assertEquals(5, main("const mut c = new C(4); c.same().v = 5; return c.v;"));
    }

    @Test
    void chainsTakeLabelsDefaultsAndReadsOfTheObject() throws Exception {
        assertEquals(11, main("const mut c = new C(4); c.add(1).add(times: 2, by: 3); return c.v;"));
        assertEquals(10, main("const mut c = new C(4); c.add(1); const v = c.v; c.add(v).add(0); return c.v;"));
    }

    @Test
    void aFieldCanBeChained() throws Exception {
        assertEquals(7, run(COUNTER + """
                define class D as pub let mut C c; end
                pub fnc main(): int { const mut d = new D(new C(4)); d.c.add(1).add(2); return d.c.v; }
                """));
    }

    @Test
    void aListElementCanBeChained() throws Exception {
        assertEquals(7, main("const mut xs = [new C(4)]; xs[0].add(1).add(2); return xs[0].v;"));
    }

    @Test
    void theResultCanBeLent() throws Exception {
        assertEquals(44, main("const c = new C(4); return look(c.same()) * 10 + c.v;"));
        assertEquals(55, main("const mut c = new C(4); return look(c.add(1)) * 10 + c.v;"));
    }

    @Test
    void theResultCanBeReturnedOrRenamed() throws Exception {
        assertEquals(4, main("const c = new C(4); const d = c.same(); return d.v;"));
        assertEquals(7, run(COUNTER + """
                fnc make(): C { const mut c = new C(4); return c.add(1).add(2); }
                pub fnc main(): int { const c = make(); return c.v; }
                """));
    }

    @Test
    void oneObjectNeverGetsASecondOwner() {
        refusedMain("const c = new C(4); const d = c.same(); return c.v + d.v;", "E_MOVED");
        refusedMain("const c = new C(4); const mut d = c.same(); d.v = 9; return c.v;", "E_MOVED");
        refusedMain("const mut xs = [new C(4)]; const mut d = xs[0].same(); d.v = 9; return xs[0].v;", "E_MOVE_UNPROVEN");
        refusedMain("const c = new C(4); return keep(take! c.same()) + c.v;", "E_MOVED");
        refusedMain("const mut c = new C(4); c.add(1).add(keep(take! c)); return 1;", "E_BORROW");
    }

    @Test
    void aConstantCannotBeChangedThroughTheResult() {
        refusedMain("const c = new C(4); c.add(1).add(2); return c.v;", "E_MUTABILITY");
        refusedMain("const c = new C(4); c.same().add(2); return c.v;", "E_MUTABILITY");
        refusedMain("const c = new C(4); c.same().v = 2; return c.v;", "E_MUTABILITY");
        refused(COUNTER + "fnc sly(C c): int { c.same().add(1); return c.v; }\npub fnc main(): int { return 1; }",
                "E_MUTABILITY");
        refused(method("pub mtd sly(): int { self.same().v = 9; return 1; }"), "E_MUTABILITY");
        refused(method("pub mtd sly(): int { const mut me = same(); me.v = 9; return 1; }"), "Atto ownership error");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "pub add(int by) -> this { self.v = self.v + by; return self; }",
            "pub mtd add(mut self)(int by): this { self.v = self.v + by; return self; }",
            "pub mtd add(mut this)(int by): this { this.v = this.v + by; return this; }",
            "pub this <- add(int by) { self.v = self.v + by; return self; }",
            "pub mtd add(int by): this { if by > 100 then return self; fi self.v = self.v + by; return self; }",
            "pub mtd one(): this { self.v = self.v + 1; return self; } "
                    + "pub mtd add(int by): this { self.v = self.v + by - 1; return self.one(); }",
            "pub mtd one(): this { self.v = self.v + 1; return self; } "
                    + "pub mtd add(int by): this { self.v = self.v + by - 2; return one().one(); }",
            "pub mtd add<T>(T by): this { self.v = self.v + 1; return self; }",
    })
    void everyWayToWriteTheMethod(String add) throws Exception {
        long expected = add.contains("<T>") ? 6 : 7;
        assertEquals(expected, run("define class C as pub let int v; " + add + " end\n"
                + "pub fnc main(): int { const mut c = new C(4); c.add(1).add(2); return c.v; }"));
    }

    @Test
    void aFunctionValueInsideKeepsItsOwnResult() throws Exception {
        assertEquals(4, run("define class C as pub let int v; "
                + "pub mtd set(): this { const f = |int x| -> int { return x + 1; }; self.v = f(3); return self; } end\n"
                + "pub fnc main(): int { const mut c = new C(9); return c.set().v; }"));
    }

    @Test
    void genericClassesChain() throws Exception {
        assertEquals(7, run("define class Box<T> as pub let T v; pub mtd put(T x): this { self.v = x; return self; } end\n"
                + "pub fnc main(): int { const mut b = new Box<int>(1); return b.put(5).put(7).v; }"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "pub mtd bad(): this { return new C(1); }",
            "pub mtd bad(self other): this { return other; }",
            "pub mtd bad(self other, bool f): this { if f then return other; fi return self; }",
            "pub mtd bad(self other, bool f): this { return f ? self : other; }",
            "pub mtd bad(): this { return self.like(); }",
            "pub mtd bad(self other): this { return other.same(); }",
            "pub mtd bad(): this { const me = self; return me; }",
            "pub mtd bad(): this { return copy! self; }",
    })
    void onlyTheReceiverItselfCanBeReturned(String bad) {
        refused(method(bad), "E_RETURN_THIS: method 'bad'");
    }

    @Test
    void aReceiverIsRequired() {
        refused("fnc f(): this { return 1; }\npub fnc main(): int { return 1; }", "E_RETURN_THIS: only a method");
        refused(method("pub static fnc f(): this { return new C(1); }"), "a static function has no receiver");
        refused(method("pub async mtd f(): this { return self; }"), "a method that can wait");
        refused(method("pub suspends mtd f(): this { return self; }"), "a method that can wait");
        refused("define actor A as state { let int n = 0; } pub mtd f(): this { return self; } end\n"
                + "pub fnc main(): int { return 1; }", "E_RETURN_THIS");
    }

    @Test
    void thisIsAWholeResultTypeOnly() {
        refused(method("pub mtd f(): Option<this> { return Some(self); }"), "return value");
    }

    @Test
    void aSubclassKeepsItsOwnTypeAndThePromise() throws Exception {
        String base = "define class A as pub let int v; pub mtd same(): this { return self; } end\n";
        assertEquals(8, run(base + "define class B extends A as pub mtd twice(): int { return self.v * 2; } end\n"
                + "pub fnc main(): int { const b = new B(4); return b.same().twice(); }"));
        assertEquals(4, run(base + "define class B extends A as pub mtd same(): this { return self; } end\n"
                + "pub fnc main(): int { const b = new B(4); return b.same().v; }"));
        refused(base + "define class M extends A as end\n"
                + "define class B extends M as pub mtd same(): self { return self; } end\n"
                + "pub fnc main(): int { return 1; }", "'B.same' must return ': this', as A promises");
    }

    @Test
    void aSubclassMayPromiseMore() throws Exception {
        assertEquals(4, run("define class A as pub let int v; pub mtd same(): self { return self; } end\n"
                + "define class B extends A as pub mtd same(): this { return self; } end\n"
                + "fnc use(A a): int { return a.same().v; }\n"
                + "pub fnc main(): int { const b = new B(4); return use(b); }"));
    }

    @Test
    void interfacesCarryThePromise() throws Exception {
        String api = "define interface I as fnc same(): this; fnc get(): int; end\n";
        String get = " pub mtd get(): int { return self.v; } end\n";
        String use = "fnc use(I i): int { return i.same().same().get(); }\n"
                + "pub fnc main(): int { const c = new C(4); return use(c); }";
        assertEquals(4, run(api + "define class C implements I as pub let int v; pub mtd same(): this { return self; }"
                + get + use));
        refused(api + "define class C implements I as pub let int v; pub mtd same(): self { return self; }"
                + get + use, "does not implement interface 'I'");
        refused(api + "define class C implements I as pub let int v; pub mtd same(): C { return self; }"
                + get + use, "does not implement interface 'I'");
        refused(api + "define interface J extends I as fnc same(): self; end\npub fnc main(): int { return 1; }",
                "conflicting member");
        refused(api + "define class C implements I as pub let int v; pub mtd same(): this { return self; }" + get
                + "pub fnc main(): int { const I i = new C(4); const j = i.same(); return i.get() + j.get(); }",
                "E_MOVED");
    }

    @Test
    void anInterfaceThatAsksForSelfAcceptsThis() throws Exception {
        assertEquals(4, run("define interface I as fnc same(): self; end\n"
                + "define class C implements I as pub let int v; pub mtd same(): this { return self; } end\n"
                + "pub fnc main(): int { const c = new C(4); return c.same().v; }"));
    }

    @Test
    void traitDefaultsAndAbstractMethods() throws Exception {
        assertEquals(4, run("define trait T as same(): this { return self; } end\n"
                + "define class C implements T as pub let int v; end\n"
                + "pub fnc main(): int { const c = new C(4); return c.same().v; }"));
        assertEquals(4, run("define abstract class A as pub abstract mtd same(): this; end\n"
                + "define class C extends A as pub let int v; pub mtd same(): this { return self; } end\n"
                + "pub fnc main(): int { const c = new C(4); return c.same().v; }"));
    }
}

package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A method with no written receiver mode writes its object if anything it does writes it. */
final class InferredReceiverWritesTest {
    private static final String OUTER = """
            fnc grow(mut Array<int> xs): void { xs.add(42); return; }
            define class Inner as
              pub let int n = 1;
              pub add(int by): void { self.n = self.n + by; return; }
            end
            define class Outer as
              pub let mut Inner inner = new Inner();
              pub let mut Array<int> items = Array.of(1);
              pub let int v = 1;
              pub go(): int { BODY }
              step(): void { self.last(); return; }
              last(): void { self.v = 42; return; }
              down(int k): void { if k > 0 do self.v = self.v + 1; self.down(k - 1); fi return; }
              ping(int k): void { if k > 0 do self.pong(k - 1); fi return; }
              pong(int k): void { self.v = 42; self.ping(k); return; }
            end
            """;
    private static final String OWNED =
            "pub fnc main(): int { val mut Outer o = new Outer(); return o.go() + 0; }\n";
    private static final String READ_ONLY = """
            fnc poke(borrow Outer o): int { return o.go(); }
            pub fnc main(): int { val mut Outer o = new Outer(); return poke(borrow! o); }
            """;

    private static long run(String source) throws Exception {
        assertNotNull(OresCompiler.parseAndTypeCheck(source));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "writes.atto").build()).asLong();
        }
    }

    private static void rejects(String source) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source)).getMessage();
        // An exclusive loan of a field through a read-only self is E_BORROW.
        assertTrue(message.contains("E_MUTABILITY") || message.contains("E_BORROW: cannot mutably reborrow"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "self.last(); return self.v;",
            "last(); return self.v;",
            "self.step(); return self.v;",
            "self.down(41); return self.v;",
            "self.ping(3); return self.v;",
            "self.inner.add(41); return self.inner.n;",
            "self.inner.n = 42; return self.inner.n;",
            "self.items.add(42); return self.items.get(1);",
            "grow(borrow! self.items); return self.items.get(1);",
    })
    void anIndirectWriteNeedsAWritableObject(String body) throws Exception {
        String type = OUTER.replace("BODY", body);
        assertEquals(42, run(type + OWNED));
        rejects(type + READ_ONLY);
        // `(self)` promises not to write, however the write happens.
        rejects(type.replace("go()", "go(self)") + OWNED);
    }

    @Test void anIndirectReadWorksThroughAReadOnlyBorrow() throws Exception {
        String type = OUTER.replace("BODY", "return self.seen() + self.items.size + self.inner.n;")
                .replace("  step()", "  seen(): int { return self.v + 39; }\n  step()");
        assertEquals(42, run(type + READ_ONLY));
    }

    @Test void aParameterDoesNotBecomeWritableThroughItsFields() {
        String type = OUTER.replace("BODY", "return 1;");
        String main = "pub fnc main(): int { val mut Outer o = new Outer(); return use(borrow! o); }";
        for (String write : new String[] {"o.items.add(1);", "o.inner.add(1);"}) {
            String message = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                    type + "fnc use(Outer o): int { " + write + " return 1; }\n" + main)).getMessage();
            assertTrue(message.contains("through immutable borrow 'o'"), message);
        }
    }

    private static final String BASE = """
            define class P as
              pub let int n = 0;
              pub go(): void { self.hit(); return; }
              pub hit(): void { return; }
            end
            define class C extends P as
              pub hit(): void { OVERRIDE return; }
              deep(): void { self.n = 42; return; }
            end
            """;

    @ParameterizedTest
    @ValueSource(strings = {"self.n = 42;", "self.deep();"})
    void aBaseMethodWritesIfAnOverrideDoes(String body) throws Exception {
        String types = BASE.replace("OVERRIDE", body);
        for (String call : new String[] {"hit", "go"}) {
            assertEquals(42, run(types
                    + "pub fnc main(): int { val mut P p = new C(); p." + call + "(); return p.n + 0; }"));
            rejects(types + "fnc use(borrow P p): int { p." + call + "(); return p.n + 0; }\n"
                    + "pub fnc main(): int { val mut P p = new C(); return use(borrow! p); }");
        }
    }

    @Test void anOverrideOfAReadOnlyMethodCannotWrite() throws Exception {
        String main = "pub fnc main(): int { val mut P p = new C(); p.hit(); return p.n + 42; }";
        for (String receiver : new String[] {"(self)", "(self)()", "(self P)()"}) {
            String types = BASE.replace("pub hit(): void { return; }", "pub hit" + receiver + ": void { return; }");
            rejects(types.replace("OVERRIDE", "self.deep();") + main);
            rejects(types.replace("OVERRIDE", "self.n = 1;") + main);
            rejects(types.replace("OVERRIDE", "").replace("  pub hit():", "  pub hit(mut self)():") + main);
            assertEquals(42, run(types.replace("OVERRIDE", "") + main));
        }
    }

    private static final String OUTSIDE = """
            define class Counter as
              pub let int n = 2;
              bump(): void { self.n = self.n + 40; return; }
            end
            """;
    private static final String COUNTED =
            "\npub fnc main(): int { val c = new Counter(); val got = c.go(); return got + 0; }\n";

    @ParameterizedTest
    @ValueSource(strings = {"(mut self: Counter)", "(mut Counter self)", "(Counter)"})
    void aMethodOutsideItsClassCanWrite(String receiver) throws Exception {
        for (String write : new String[] {"self.n = self.n + 40;", "self.bump();"}) {
            String method = "pub mtd " + receiver + " go(): int { " + write + " return self.n; }\n";
            assertEquals(42, run(OUTSIDE + method + COUNTED));
            assertEquals(42, run(method + OUTSIDE + COUNTED));
            rejects(OUTSIDE + method + "pub fnc main(): int { const c = new Counter(); return c.go() + 0; }");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"(self: Counter)", "(Counter self)"})
    void aMethodOutsideItsClassKeepsItsPromiseNotToWrite(String receiver) throws Exception {
        String method = "pub mtd " + receiver + " go(): int { BODY return self.n + 40; }\n";
        assertEquals(42, run(OUTSIDE + method.replace("BODY", "") + COUNTED));
        for (String write : new String[] {"self.n = 3;", "self.bump();"}) {
            rejects(OUTSIDE + method.replace("BODY", write) + COUNTED);
            rejects(method.replace("BODY", write) + OUTSIDE + COUNTED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"(mut Counter)", "(mut Counter other)", "(Counter other)", "(mut other: Counter)"})
    void aReceiverOutsideItsClassIsNamedSelf(String receiver) {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                OUTSIDE + "pub mtd " + receiver + " go(): int { return 42; }\n" + COUNTED));
    }

    private static final String COUNTER = """
            define pub class Counter as
              pub let int n = 0;
              pub touch() -> int { return self.n; }
            end
            """;
    private static final String WRITING_COUNTER = COUNTER.replace("return self.n;", "self.n = 42; return self.n;");
    private static final String HOLDER = """
            import class Counter from "./counter.atto";
            define pub class Holder as
              pub let mut Counter counter;
              pub go() -> int { return self.counter.touch(); }
            end
            """;

    private static Map<String, String> units(String counter, String use) {
        Map<String, String> units = new LinkedHashMap<>();
        // The user comes first, so the answer can't depend on the order of the files.
        units.put("main.atto", "import class Holder from \"./holder.atto\";\nimport class Counter from \"./counter.atto\";\n" + use);
        units.put("holder.atto", HOLDER);
        units.put("counter.atto", counter);
        return units;
    }

    private static final String HOLDER_OWNED =
            "pub fnc main(): int { val mut Holder h = new Holder(new Counter()); return h.go(); }\n";
    private static final String HOLDER_READ = """
            fnc use(borrow Holder h): int { return h.go(); }
            pub fnc main(): int { val mut Holder h = new Holder(new Counter()); return use(borrow! h); }
            """;

    @Test void importersSeeAWriteTwoFilesAway() {
        assertDoesNotThrow(() -> new IncrementalCompiler().compile(units(WRITING_COUNTER, HOLDER_OWNED)));
        assertDoesNotThrow(() -> new IncrementalCompiler().compile(units(COUNTER, HOLDER_READ)));
        assertMutability(() -> new IncrementalCompiler().compile(units(WRITING_COUNTER, HOLDER_READ)));
    }

    @Test void aMethodThatStartsWritingRebuildsItsImporters() throws Exception {
        var compiler = new IncrementalCompiler();
        compiler.compile(units(COUNTER, HOLDER_READ));
        assertMutability(() -> compiler.compile(units(WRITING_COUNTER, HOLDER_READ)));

        compiler.clear();
        compiler.compile(units(COUNTER, HOLDER_OWNED));
        var changed = compiler.compile(units(WRITING_COUNTER, HOLDER_OWNED));
        assertTrue(changed.rebuilt("holder.atto"));
        assertTrue(changed.rebuilt("main.atto"));
    }

    private static void assertMutability(org.junit.jupiter.api.function.Executable build) {
        Throwable failure = assertThrows(Throwable.class, build);
        assertTrue(String.valueOf(failure.getMessage()).contains("E_MUTABILITY"), failure.toString());
    }

    @Test void anHttpHandlerStaysReadOnly() {
        String handler = """
                define class Handler as
                  pub let int hits = 0;
                  pub dispatch(rebind mut HttpExchange request) -> void { CALL
                    request.respond(200, "text/plain", "ok");
                    return;
                  }
                  count() -> void { self.hits = self.hits + 1; return; }
                end
                pub fnc main(): int { return 0; }
                """;
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(handler.replace("CALL", "")));
        rejects(handler.replace("CALL", "self.count();"));
    }
}

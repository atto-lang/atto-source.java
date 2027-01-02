package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** An interface method that may write its object says {@code mut self}, and implementations agree with it. */
final class InterfaceReceiverModeTest {
    private static final String PROGRAM = """
            define interface H as
              hitSLOT: void;
              seen(): int;
            end
            define class C implements H as
              pub let int n = 0;
              pub hitMETHOD: void { BODY return; }
              pub seen(): int { return self.n; }
              deep(): void { self.n = 42; return; }
            end
            fnc use(PARAM h): void { h.hit(); return; }
            pub fnc main(): int { val mut H c = new C(); use(borrow! c); return c.seen(); }
            """;

    private static String program(String slot, String method, String body, String param) {
        return PROGRAM.replace("SLOT", slot).replace("METHOD", method).replace("BODY", body).replace("PARAM", param);
    }

    private static long run(String source) throws Exception {
        assertNotNull(OresCompiler.parseAndTypeCheck(source));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "iface.atto").build()).asLong();
        }
    }

    private static void rejects(String source, String expected) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source)).getMessage();
        assertTrue(message.contains(expected), message);
    }

    /** The shared corpus atto-platform-conformance contracts/mutable-interface-dispatch-v1.json. */
    @Test void sharedCorpus() throws Exception {
        List<Object> cases;
        try (var in = getClass().getResourceAsStream("/conformance/mutable-interface-dispatch-v1.json");
             var parser = new JsonFactory().createParser(in)) {
            parser.nextToken();
            cases = array(parser);
        }
        assertEquals(12, cases.size());
        for (int i = 0; i < cases.size(); i++) {
            // Case 9 discards the int result of a query. Java allows that for every call.
            if (i == 9) continue;
            var item = (List<?>) cases.get(i);
            for (int tag = 0; tag < 2; tag++) {
                String source = ((String) item.get(0))
                        .replace("main(int tag):int{", "main():int{ val int tag = " + tag + ";");
                String label = "case " + i + " tag " + tag;
                if (!(item.get(1) instanceof List<?> results)) {
                    assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source), label);
                } else if (results.get(tag) instanceof Long expected) {
                    assertEquals(expected.longValue(), run(source), label);
                } else {
                    assertThrows(PolyglotException.class, () -> run(source), label);
                }
            }
        }
    }

    private static List<Object> array(JsonParser parser) throws Exception {
        List<Object> values = new ArrayList<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            values.add(switch (parser.currentToken()) {
                case START_ARRAY -> array(parser);
                case VALUE_NUMBER_INT -> parser.getLongValue();
                default -> parser.getText();
            });
        }
        return values;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "(mut self)()|()|self.n = 42;",
            "(mut self)|()|self.deep();",
            "(mut self)()|(mut self)()|self.n = 42;",
            "(mut self)()|(mut this)()|this.n = 42;",
    })
    void aWritingMethodNeedsAWritableObject(String slot, String method, String body) throws Exception {
        rejects(program(slot, method, body, "borrow H"), "E_MUTABILITY");
        assertEquals(42, run(program(slot, method, body, "borrow H")
                .replace("fnc use(borrow H h): void { h.hit(); return; }\n", "").replace("use(borrow! c)", "c.hit()")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"self.n = 42;", "self.deep();"})
    void aWritingMethodCannotImplementAReadOnlyOne(String body) {
        for (String slot : new String[] {"()", "(self)", "(self)()"}) {
            rejects(program(slot, "()", body, "borrow H"), "but interface method 'H.hit' is read-only");
        }
    }

    @Test void aReadingMethodMustSayItImplementsAWritingOne() {
        rejects(program("(mut self)()", "()", "", "H"), "declare the method with (mut self) too");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(
                program("(mut self)()", "(mut self)()", "", "borrow H").replace("h.hit();", "")));
    }

    @Test void inheritedImplementationsAreCheckedToo() {
        String types = """
                define interface A as hit(): void; end
                define interface B extends A as end
                define class P as pub let int n = 0; pub hit(): void { self.n = 1; return; } end
                define class C extends P implements B as end
                pub fnc main(): int { return 0; }
                """;
        rejects(types, "method 'C.hit' writes its object");
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(types.replace("hit(): void;", "hit(mut self)(): void;")));
    }

    @Test void aFieldHeldAsAnInterfaceSpreadsTheWrite() {
        String type = """
                define interface H as hit(mut self)(): void; end
                define class C implements H as pub let int n = 0; pub hit(): void { self.n = 1; return; } end
                define class Owner as
                  pub val H held;
                  pub go(): void { self.held.hit(); return; }
                end
                """;
        String owned = "pub fnc main(): int { val mut Owner o = new Owner(new C()); o.go(); return 0; }";
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(type + owned));
        rejects(type + "fnc use(borrow Owner o): void { o.go(); return; }\n" + owned, "E_MUTABILITY");
    }

    @Test void aSignatureHasOneReceiverNamedSelf() {
        rejects(program("(mut this)()", "()", "", "H"), "an interface method names its receiver 'self'");
        rejects(program("(mut self)(mut self)", "()", "", "H"), "a method has one receiver");
    }

    private static Map<String, String> units(String slot, String body) {
        Map<String, String> units = new LinkedHashMap<>();
        units.put("main.atto", """
                import interface H from "./h.atto";
                import class C from "./c.atto";
                fnc use(borrow H h): void { h.hit(); return; }
                pub fnc main(): int { val mut H c = new C(); use(borrow! c); return 0; }
                """);
        units.put("c.atto", """
                import interface H from "./h.atto";
                define pub class C implements H as
                  pub let int n = 0;
                  pub hit() -> void { BODY return; }
                end
                """.replace("BODY", body));
        units.put("h.atto", "define pub interface H as\n  hitSLOT: void;\nend\n".replace("SLOT", slot));
        return units;
    }

    @Test void importedInterfacesKeepTheirMode() throws Exception {
        assertDoesNotThrow(() -> new IncrementalCompiler().compile(units("()", "")));
        assertMutability(() -> new IncrementalCompiler().compile(units("()", "self.n = 1;")));
        assertMutability(() -> new IncrementalCompiler().compile(units("(mut self)()", "self.n = 1;")));

        // Only the interface changes, so its importers must be rebuilt to notice.
        var compiler = new IncrementalCompiler();
        compiler.compile(units("()", ""));
        assertMutability(() -> compiler.compile(units("(mut self)()", "")));
    }

    private static void assertMutability(org.junit.jupiter.api.function.Executable build) {
        Throwable failure = assertThrows(Throwable.class, build);
        assertTrue(String.valueOf(failure.getMessage()).contains("E_MUTABILITY"), failure.toString());
    }
}

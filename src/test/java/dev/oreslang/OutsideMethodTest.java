package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** Methods written outside their class: {@code mtd (Box<T> self) name(...)}, in a file and in a module. */
class OutsideMethodTest {
    private static void check(String source) {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(source)));
    }

    private static void gives(long expected, String source) throws Exception {
        check(source);
        try (Context context = Context.newBuilder("ores").option("engine.WarnInterpreterOnly", "false").build()) {
            assertEquals(expected, context.eval(Source.newBuilder("ores", source, "m.atto").build()).asLong(), source);
        }
    }

    private static void refused(String code, String source) {
        String message = String.valueOf(
                assertThrows(IllegalArgumentException.class, () -> check(source), source).getMessage());
        assertTrue(message.contains(code), code + " expected for " + source + "\n" + message);
    }

    private static final String PAIR = """
            define pub class Two<A, B> as
              let mut A first;
              let mut B second;
            end
            """;
    private static final String METHODS = """
            pub mtd (Two<A, B> self) left(): A { return copy! self.first; }
            pub mtd (self: Two<A, B>) right(): B { return copy! self.second; }
            pub mtd (mut self: Two<A, B>) put(rebind A next): void { set self.first <- take! next; }
            pub mtd (mut Two<A, B> self) put_right(rebind B next): void { set self.second <- take! next; }
            pub mtd (Two<A, B>) both(rebind A next): A { set self.first <- take! next; return copy! self.first; }
            """;
    private static final String USE = """
            pub fnc main(): int {
              let mut two = new %sTwo<int, int>(1, 20);
              val before = two.left();
              two.put(before + 1);
              val old = two.right();
              two.put_right(300);
              val now = two.left();
              return two.both(now * 1000) + old + two.right();
            }
            """;

    @Test void everyReceiverOfAGenericClassWorks() throws Exception {
        gives(2320, PAIR + METHODS + USE.formatted(""));
        gives(2320, METHODS + PAIR + USE.formatted(""));
    }

    @Test void aModuleMayWriteThemToo() throws Exception {
        gives(2320, "define module pairs as\n" + PAIR + METHODS + "end\n" + USE.formatted("pairs."));
        gives(2320, "define module pairs as\n" + METHODS + PAIR + "end\n" + USE.formatted("pairs."));
        gives(2320, "define module pairs as define pub enum Kind as Small, Large end\n" + PAIR + METHODS + "end\n"
                + USE.formatted("pairs."));
        gives(7, """
                define module counts as
                  define pub class Counter as let mut int n = 0; end
                  pub mtd (mut self: Counter) add(int by): void { set self.n <- self.n + by; }
                  pub mtd (Counter self) get(): int { return self.n; }
                end
                pub fnc main(): int { let mut c = new counts.Counter(); c.add(7); return c.get(); }
                """);
    }

    @Test void aModuleOnlyReachesItsOwnClasses() throws Exception {
        gives(12, """
                define module a as
                  define pub class Box as let mut int n = 1; end
                  pub mtd (Box self) get(): int { return self.n; }
                end
                define module b as
                  define pub class Box as let mut int n = 1; end
                  pub mtd (Box self) get(): int { return self.n + 10; }
                end
                pub fnc main(): int { val x = new a.Box(); val y = new b.Box(); return x.get() + y.get(); }
                """);
        refused("does not name a class declared in module a", """
                define pub class Box as let mut int n = 1; end
                define module a as pub mtd (self: Box) get(): int { return self.n; } end
                pub fnc main(): int { return 1; }
                """);
    }

    @Test void aModuleStaysPrivateWhenItsClassGetsAMethod() {
        var module = Parser.parse("""
                define private module a as
                  define pub class Box as let mut int n = 1; end
                  pub mtd (Box self) get(): int { return self.n; }
                end
                pub mtd (mut self: Box) add(): void { set self.n <- self.n + 1; }
                pub fnc main(): int { return 1; }
                """).modules().getFirst();
        assertEquals("a", module.name());
        assertEquals(dev.oreslang.ast.Ast.Visibility.PRIVATE, module.visibility());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Two self", "self: Two", "Two<A> self", "Two<B, A> self", "self: Two<A, C>", "Two<A, B, B> self"})
    void theTypeParametersAreRepeated(String receiver) {
        String method = "pub mtd (" + receiver + ") left(): int { return 1; }\n";
        refused("E_GENERIC: the receiver of 'left' must repeat the type parameters of class Two",
                PAIR + method + "pub fnc main(): int { return 1; }");
        refused("E_GENERIC: the receiver of 'left' must repeat the type parameters of class Two",
                "define module pairs as\n" + PAIR + method + "end\npub fnc main(): int { return 1; }");
    }

    @Test void otherMistakesAreRefused() {
        String main = "pub fnc main(): int { return 1; }";
        refused("must repeat the type parameters", "define pub class One as let mut int n = 1; end"
                + " pub mtd (One<T> self) get(): int { return 1; } " + main);
        refused("duplicates a method", PAIR + METHODS + "pub mtd (Two<A, B> self) left(): A { return self.first; } " + main);
        refused("E_", PAIR + "pub mtd (Two<A, B> self) put(A next): void { set self.first <- next; } " + main);
    }
}

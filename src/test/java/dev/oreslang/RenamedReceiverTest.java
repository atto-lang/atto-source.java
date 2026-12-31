package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** {@code name(mut this)(params)}: a receiver may have a name other than {@code self}. */
final class RenamedReceiverTest {
    private static final String COUNTER = """
            define class Counter as
              let int count = 40;
              pub bump(mut this)(int by) -> void { set this.count <- this.count + by; return; }
              pub read() -> int { return self.count; }
            end
            pub fnc main(): int { val c = new Counter(); c.bump(2); return c.read(); }
            """;

    private static long run(String source) throws Exception {
        assertNotNull(OresCompiler.parseAndTypeCheck(source));
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "receiver.atto").build()).asLong();
        }
    }

    private static String rejection(String source) {
        return assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source)).getMessage();
    }

    @Test void anyIdentifierNamesTheReceiver() throws Exception {
        assertEquals(42, run(COUNTER));
        assertEquals(42, run(COUNTER.replace("this", "node")));
        // The next method still uses `self`, and `this` is an ordinary name outside the method.
        assertEquals(42, run(COUNTER.replace("return c.read(); }", "val int this = c.read(); return this; }")));
    }

    @Test void theReceiverReachesMethodsLambdasAndSameNamedMembers() throws Exception {
        assertEquals(42, run("""
                define class Node as
                  let int me = 40;
                  add(mut self)(int by) -> void { set self.me <- self.me + by; return; }
                  pub bump(mut me)(int by) -> int { me.add(by); return me.me; }
                end
                pub fnc main(): int { val n = new Node(); return n.bump(2); }
                """));
    }

    @Test void renamingKeepsTheMethodIdentity() {
        Ast.MethodDecl renamed = method(COUNTER);
        Ast.MethodDecl plain = method(COUNTER.replace("this", "self"));
        assertEquals(plain, renamed);
        assertEquals(new Ast.MethodArity("bump", 1), renamed.overloadIdentity());
        for (String other : new String[]{"pub bump(int by)", "pub bump(mut self)(int by)", "pub bump(mut it)(int by)"}) {
            String duplicate = COUNTER.replace("  pub read", "  " + other + " -> void { return; }\n  pub read");
            assertTrue(rejection(duplicate).contains("bump"), () -> rejection(duplicate));
        }
    }

    private static Ast.MethodDecl method(String source) {
        return assertInstanceOf(Ast.ClassDecl.class,
                Parser.parse(source).modules().getFirst().declarations().getFirst()).methods().getFirst();
    }

    @Test void overloadsByArityStayDistinct() throws Exception {
        assertEquals(42, run(COUNTER
                .replace("  pub read", "  pub bump(mut it)() -> void { set it.count <- it.count + 1; return; }\n  pub read")
                .replace("c.bump(2)", "c.bump(1); c.bump()")));
    }

    @Test void selfIsNotASecondNameForARenamedReceiver() {
        String message = rejection(COUNTER.replace("this.count + by", "self.count + by"));
        assertTrue(message.contains("names its receiver 'this'"), message);
    }

    @Test void stringInterpolationSeesTheRenamedReceiver() throws Exception {
        String label = """
                define class Label as
                  let String text = "ab";
                  pub show(mut this)(String tail) -> String { return `${this.text}${`-${this.text}`}${tail}`; }
                end
                pub fnc main(): int { val l = new Label(); if l.show("!") eq "ab-ab!" do return 42; fi return 1; }
                """;
        assertEquals(42, run(label));
        String message = rejection(label.replace("-${this.text}", "-${self.text}"));
        assertTrue(message.contains("names its receiver 'this'"), message);
    }

    @Test void theReceiverCannotBeShadowedOrDiscarded() {
        rejection(COUNTER.replace("(int by)", "(int this)"));
        rejection(COUNTER.replace("{ set this", "{ let int this = 1; set this"));
        assertTrue(rejection(COUNTER.replace("(mut this)", "(mut _)")).contains("cannot name a mutable receiver"));
    }

    @Test void aReadOnlyReceiverMayHaveItsOwnParentheses() throws Exception {
        String type = "define class C as pub let int n = 40; pub ping(self)(int by): int { return self.n + by; } "
                + "pub seen(self)(): int { return self.n; } end\n"
                + "fnc use(borrow C c): int { return c.ping(2) + c.seen() - 40; }\n"
                + "pub fnc main(): int { val C c = new C(); return use(borrow! c); }";
        assertEquals(42, run(type));
        for (String bad : new String[] {
                type.replace("{ return self.n; }", "{ self.n = 1; return self.n; }"),
                type.replace("(self)()", "(self)(self)"),
                type.replace("(self)()", "(self)(mut self)"),
                type.replace("pub seen(self)()", "pub ping(self, int by)")}) {
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(bad));
        }
    }

    @Test void aMethodHasOneReceiver() throws Exception {
        String source = """
                define class Counter as
                  pub let int value = 1;
                  pub change%s: int { %s.value = 9; return %s.value; }
                end
                pub fnc main(): int { val c = new Counter(); return c.change() + 33; }
                """;
        for (String once : new String[]{"()", "(mut self) ()", "(mut self)"}) {
            assertEquals(42, run(source.formatted(once, "self", "self")), once);
        }
        for (String twice : new String[]{"(mut self) (mut self)", "(mut self) (self)", "(mut self, mut self)",
                "(mut self) (mut self, int n)", "(mut self) (int n, mut self)", "(self, self)"}) {
            String message = rejection(source.formatted(twice, "self", "self"));
            assertTrue(message.contains("a method has one receiver"), twice + ": " + message);
        }
        for (String twice : new String[]{"(mut this) (mut self)", "(mut this) (mut this)"}) {
            String message = rejection(source.formatted(twice, "this", "this"));
            assertTrue(message.contains("a method has one receiver"), twice + ": " + message);
        }
        rejection(source.formatted("(mut self) (mut this)", "self", "self"));
        assertNotNull(Parser.parse(source.formatted("(mut self) (self other)", "self", "self")));
    }

    @Test void aMutableParameterIsStillAParameter() throws Exception {
        assertEquals(42, run("""
                define class Box as
                  pub let int value = 41;
                  pub into(mut Box other) -> void { set other.value <- other.value + 1; return; }
                end
                pub fnc main(): int {
                  val a = new Box(); val mut Box b = new Box();
                  a.into(borrow! b);
                  return b.value;
                }
                """));
    }
}

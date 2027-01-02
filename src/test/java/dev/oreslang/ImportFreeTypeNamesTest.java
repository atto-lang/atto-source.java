package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.types.PrimitiveSpelling;
import java.util.List;
import java.util.Map;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Import-free primitive names: every spelling of a width is one type (atto-spec automatic-prelude-v1). */
final class ImportFreeTypeNamesTest {
    private static int run(String source) throws Exception {
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, source, "names.atto")
                    .mimeType(OresLanguage.MIME_TYPE).build()).asInt();
        }
    }

    private static String refusal(String source) {
        return assertThrows(PolyglotException.class, () -> run(source), source).getMessage();
    }

    @ParameterizedTest
    @ValueSource(strings = {"int", "i64", "int64"})
    void oneSignedWord(String name) throws Exception {
        for (String source : List.of(
                "fnc add(@ a, b: @): @ { return a + b; } pub fnc main(): @ { val @ x = 40; return add(x, 2); }",
                "pub fnc main(): int { val Option<@> x = Some(42); "
                        + "do match x over on Some(v) -> { return v; } on None -> { return 1; } end return 2; }",
                "pub fnc main(): int { val List<@> x = [40, 2]; return x[0] + x[1]; }",
                "define class Box1 as pub val @ v; constructor(@ v) { self.v = v; } end "
                        + "pub fnc main(): int { val Box1 b = new Box1(42); return b.v; }",
                "fnc apply(fnc(@)->@ f, @ x): @ { return f(x); } pub fnc main(): int { return apply(|@ n| -> { ^ n + 1; }, 41); }",
                // The dot of `end.` does not make the next word a member.
                "@ <- foo()\nbegin\n  return 40;\nend.\n@ <- bar()\nbegin\n  return 2;\nend.\n"
                        + "pub fnc main(): int { return foo() + bar(); }",
                // `/` on two of them gives a double.
                "pub fnc main(): int { val @ a = 7; val @ b = 2; if a / b eq 3.5 then return 42; fi return 1; }")) {
            assertEquals(42, run(source.replace("@", name)), () -> name + ": " + source);
        }
    }

    @Test
    void spellingsMix() throws Exception {
        assertEquals(42, run("fnc f(i64 a, int b): int64 { return a + b; } "
                + "pub fnc main(): int { val int64 x = 40; val i64 y = f(x, 2); val int z = y; return z; }"));
        assertEquals(42, run("fnc f(List<int64> a): int { return a[0]; } "
                + "pub fnc main(): int { val List<i64> x = [42]; return f(x); }"));
        assertEquals(42, run("fnc f(boolean a): bool { return a; } "
                + "pub fnc main(): int { val bool x = true; if f(x) then return 42; fi return 1; }"));
        assertEquals(42, run("fnc f(int32 a): i32 { return a; } "
                + "pub fnc main(): int { val i32 x = 42; val int32 y = f(x); if y eq 42 then return 42; fi return 1; }"));
        assertEquals(42, run("fnc f(uint a): uint64 { return a; } "
                + "pub fnc main(): int { val u64 x = 42; val uint64 y = f(x); if y eq 42 then return 42; fi return 1; }"));
    }

    @Test
    void overloadsThatDifferOnlyInSpellingAreDuplicates() {
        for (String pair : List.of("int i64", "int int64", "i64 int64", "bool boolean")) {
            String[] names = pair.split(" ");
            String source = "fnc f(A a): int { return 1; } fnc f(B a): int { return 2; } pub fnc main(): int { return 3; }";
            String same = refusal(source.replace("A", names[0]).replace("B", names[0]));
            assertEquals(same, refusal(source.replace("A", names[0]).replace("B", names[1])), pair);
        }
    }

    /** Only the strict profile tracks integer widths; the default one accepts `i8 x = 9000000000`, by any name. */
    private static String strictRefusal(String source) {
        return assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheckStrictAtto(source), source).getMessage();
    }

    @Test
    void anotherWidthIsAnotherType() {
        for (String pair : List.of("int8 i8", "int16 i16", "int32 i32", "uint8 u8", "uint16 u16", "uint32 u32")) {
            String source = "pub fnc f(): int { val @ x = 9000000000; return 1; }";
            String want = strictRefusal(source.replace("@", pair.split(" ")[1]));
            assertTrue(want.contains("ATTO_STRICT_NUMERIC_LITERAL_OUT_OF_RANGE"), want);
            assertEquals(want, strictRefusal(source.replace("@", pair.split(" ")[0])));
        }
        String same = "pub fnc f(A a, B b): bool { return a eq b; }";
        for (String pair : List.of("int i64", "int int64", "int32 i32", "uint uint64", "uint u64")) {
            String[] names = pair.split(" ");
            assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(
                    same.replace("A ", names[0] + " ").replace("B ", names[1] + " ")), pair);
        }
        for (String pair : List.of("int int32", "int64 i32", "int uint", "uint32 uint64", "int8 uint8")) {
            String[] names = pair.split(" ");
            assertTrue(strictRefusal(same.replace("A ", names[0] + " ").replace("B ", names[1] + " "))
                    .contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"), pair);
        }
        refusal("pub fnc main(): int { val boolean x = 1; return 42; }");
        // Case matters.
        refusal("pub fnc main(): int { val Int64 x = 1; return 42; }");
    }

    @Test
    void anAliasGivesTheSameMessageAsItsTarget() {
        for (Map.Entry<String, String> names : Map.of("int64", "int", "int32", "i32", "uint64", "u64",
                "uint8", "u8", "boolean", "bool").entrySet()) {
            String source = "pub fnc main(): int { val @ x = \"no\"; return 42; }";
            assertEquals(refusal(source.replace("@", names.getValue())), refusal(source.replace("@", names.getKey())));
        }
    }

    @Test
    void membersAndTextKeepTheirSpelling() throws Exception {
        assertEquals(42, run("pub fnc main(): int { val string s = \"int64\"; if s.length eq 5 then return 42; fi return 1; }"));
        assertEquals("int", PrimitiveSpelling.canonical("int64"));
        assertEquals("Int64", PrimitiveSpelling.canonical("Int64"));
        var tokens = new dev.oreslang.parser.Lexer("x.int64 int64").scan();
        assertEquals("int64", tokens.get(2).lexeme());
        assertEquals("int", tokens.get(3).lexeme());
        assertEquals(5, tokens.get(3).sourceLength());
    }
}

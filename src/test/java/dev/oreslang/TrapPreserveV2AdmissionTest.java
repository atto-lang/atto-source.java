package dev.oreslang;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Parser;
import dev.oreslang.parser.Token;
import dev.oreslang.types.TypeChecker;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TrapPreserveV2AdmissionTest {
    @Test void preserveSuffixIsContiguousAndRequiresWhitespace() {
        for (String s : List.of("trap!? f()", "trap!? (f())", "trap!?\tf()", "trap!?\nf()")) {
            var tokens = new Lexer(s).scan();
            assertEquals(Token.Type.TRAP, tokens.getFirst().type());
            assertEquals("trap!?", tokens.getFirst().lexeme());
        }
        for (String s : List.of("trap!?f()", "trap!?(f())", "trap!?/*x*/ f()", "trap!?")) {
            var err = assertThrows(IllegalArgumentException.class, () -> new Lexer(s).scan());
            assertTrue(err.getMessage().contains("E_BANG_KEYWORD_WHITESPACE"));
        }
        assertEquals(Token.Type.IDENT, new Lexer("trapped!? f()").scan().getFirst().type());
        assertEquals(Token.Type.BANG_EQUAL, new Lexer("trap!=x").scan().get(1).type());
        assertEquals(Token.Type.STRING, new Lexer("\"trap!?\"").scan().getFirst().type());
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("pub trap!? fnc main(): int { return 42; }"));
    }

    private static final String OPTIONAL = "fnc maybe(): Option<int> { return None; }\n";

    @Test void preserveOptionalGuestAndRejectUnloweredDefault() {
        String src = OPTIONAL + """
            pub fnc main(): int {
                val Result<Option<int>, Error> value = trap!? maybe();
                guard value.is_ok(), value.unwrap().is_none() { return 1; }
                return 42;
            }
            """;
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42L, context.eval(OresLanguage.ID, src).asLong());
        }
        for (String spelling : List.of("trap", "trap!")) {
            String valid = OPTIONAL + "pub fnc main(): int { val Result<int, Error> v = "
                    + spelling + " maybe(); return v.is_err() ? 42 : 1; }";
            try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                assertEquals(42L, context.eval(OresLanguage.ID, valid).asLong());
            }
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(
                    valid.replace("Result<int, Error>", "Result<Option<int>, Error>"))));
        }
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                OPTIONAL + "pub fnc main(): int { val a = trap! ? maybe(); return 42; }"));
    }
}

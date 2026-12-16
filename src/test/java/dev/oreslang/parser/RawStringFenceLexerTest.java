package dev.oreslang.parser;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.parser.Token.Type.*;

final class RawStringFenceLexerTest {
    @Test void preservesRawContentAndCoordinates() {
        String body = "single ' double \" backtick ` \\n \r\n${x}";
        String input = "let x = ||'" + body + "'||;\nreturn x;";
        var tokens = new Lexer(input).scan();
        var raw = tokens.get(3);
        assertEquals(STRING, raw.type());
        assertEquals(body, raw.lexeme());
        assertEquals(1, raw.line());
        assertEquals(9, raw.column());
        assertEquals('\0', raw.stringQuote());
        assertEquals(3, tokens.get(5).line());
        assertEquals(1, tokens.get(5).column());
        assertEquals(RETURN, tokens.get(5).type());
    }

    @Test void supportedContextsAndDelimiters() {
        for (String source : List.of("|'a'|", "|\"a\"|", "|`a`|",
                "return |'a'|", "f(|'a'|, |'a'|)", "let x := |'a'|")) {
            assertTrue(new Lexer(source).scan().stream()
                    .anyMatch(t -> t.type() == STRING && t.lexeme().equals("a")), source);
        }
    }

    @Test void keepsOrdinaryTokensAndAmbiguousContexts() {
        assertEquals(List.of(IDENT, PIPE_FORWARD, IDENT, EOF),
                new Lexer("x |> f").scan().stream().map(Token::type).toList());
        assertEquals(List.of(PIPE, IDENT, PIPE, ARROW, IDENT, EOF),
                new Lexer("|x| -> x").scan().stream().map(Token::type).toList());
        assertEquals(List.of(LBRACE, PIPE, STRING, EQUAL, INT, PIPE, RBRACE, EOF),
                new Lexer("{|'key'=1|}").scan().stream().map(Token::type).toList());
        assertEquals(List.of(IDENT, GT, PIPE, STRING, PIPE, EOF),
                new Lexer("x > |'a'|").scan().stream().map(Token::type).toList());
        assertEquals("a\nb", new Lexer("'a\\nb'").scan().getFirst().lexeme());
    }

    @Test void rejectsWrongClosingFenceAndOversizedFence() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new Lexer("||'a'|").scan()).getMessage().contains("E_UNTERMINATED_RAW_STRING"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new Lexer("|".repeat(33) + "'a'" + "|".repeat(33)).scan())
                .getMessage().contains("E_RAW_FENCE_LIMIT"));
    }

    @Test void preservesAdmissionAndRescan() {
        var lexer = new Lexer("|'a'|");
        assertEquals(lexer.scan(), lexer.scan());
        assertThrows(IllegalArgumentException.class, () -> new Lexer("|'a" + (char) 0 + "b'|").scan());
        assertThrows(IllegalArgumentException.class, () -> new Lexer("|'a" + (char) 0xD800 + "b'|").scan());
    }
}

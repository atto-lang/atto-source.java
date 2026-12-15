package dev.oreslang;
import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Parser;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RemovedRtFailLexerTest {
    @Test void invalidOperationsFailBeforeParsing() {
        for (String pair : List.of("rt fail", "rt\tfail", "rt\nfail", "rt /* outer /* nested */ */ fail", "rt // comment\n fail")) {
            for (String prefix : List.of("", "return 42; ")) {
                String source = "pub fnc main(): int { " + prefix + pair + "(\"bad\"); return 42; }";
                var lex = assertThrows(IllegalArgumentException.class, () -> new Lexer(source).scan());
                assertTrue(lex.getMessage().contains("E_REMOVED_RT_FAIL"), lex::getMessage);
                var parse = assertThrows(IllegalArgumentException.class, () -> Parser.parse(source));
                assertTrue(parse.getMessage().contains("E_REMOVED_RT_FAIL"), parse::getMessage);
            }
        }
    }
    @Test void commentsLiteralsAndNamesAreNotRemovedOperations() {
        for (String source : List.of("// rt fail\n42", "/* rt fail /* nested */ */ 42",
                "\"rt fail\"", "rt_failure", "fail", "rt + fail", "rt /* fail */ other")) {
            assertDoesNotThrow(() -> new Lexer(source).scan(), source);
        }
        assertDoesNotThrow(() -> Parser.parse("pub fnc main(): int { /* rt fail */ return 42; }"));
    }
}

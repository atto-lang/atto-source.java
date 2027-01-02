package dev.oreslang;

import dev.oreslang.parser.Lexer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class BlockCommentDepthTest {
    @Test
    void maximumDepthResumesScanningAndResetsBetweenComments() {
        String comment = "/*".repeat(128) + "*/".repeat(128);
        assertEquals("42", new Lexer(comment + comment + "42").scan().getFirst().lexeme());
    }

    @Test
    void overflowPointsToTheFirstExcessOpener() {
        for (String newline : new String[] {"\n", "\r", "\r\n"}) {
            String source = "/*".repeat(128) + newline + "   /*" + "*/".repeat(129);
            var error = assertThrows(IllegalArgumentException.class, () -> new Lexer(source).scan());
            assertEquals("Oreslang lexer error at 2:4: block comment nesting exceeds 128",
                    error.getMessage());
        }
    }

    @Test
    void pipeTemplatesApplyTheSameLimitInsideHoles() {
        String accepted = "/*".repeat(128) + "*/".repeat(128);
        String rejected = "/*" + accepted + "*/";
        for (String fence : new String[] {"@|", "@@tag|"}) {
            String close = fence.equals("@|") ? "|" : "tag|";
            String hole = "${" + accepted + "42}";
            assertEquals(hole, new Lexer(fence + hole + close).scan().getFirst().lexeme());
            String source = fence + "${" + rejected + "42}" + close;
            var error = assertThrows(IllegalArgumentException.class, () -> new Lexer(source).scan());
            assertEquals("Oreslang lexer error at 1:1: Oreslang template error: template block comment nesting limit exceeded (128)",
                    error.getMessage());
        }
    }
}

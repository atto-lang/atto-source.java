package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PipeTemplateTextTest {
    @Test void staticTemplatesAndLocations() {
        var tokens = new Lexer("@@#|A | B\r\n` ' \"#|; @||").scan();
        assertEquals(Token.Type.STRING, tokens.get(0).type());
        assertEquals("A | B\r\n` ' \"", tokens.get(0).lexeme());
        assertEquals(1, tokens.get(0).line());
        assertEquals(1, tokens.get(0).column());
        assertEquals('\0', tokens.get(0).stringQuote());
        assertEquals(Token.Type.SEMICOLON, tokens.get(1).type());
        assertEquals(2, tokens.get(1).line());
        assertEquals(8, tokens.get(1).column());
        assertEquals("", tokens.get(2).lexeme());
        assertEquals(Token.Type.EOF, tokens.get(3).type());
    }

    @Test void escapeAndFenceBoundary() {
        var tokens = new Lexer("@@##|a |# b \\| \\\\ \\${x}##|;").scan();
        assertEquals("a |# b | \\ ${x}", tokens.get(0).lexeme());
        assertEquals(Token.Type.SEMICOLON, tokens.get(1).type());
        assertEquals("a |# b", new Lexer("@@##|a |# b##|").scan().get(0).lexeme());
    }

    @Test void legacyControlsRemain() {
        assertEquals("a | b", new Lexer("@@333|a | b333|").scan().get(0).lexeme());
        assertEquals("a | b", new Lexer("@@<<EOF|a | b<<EOF|").scan().get(0).lexeme());
        assertEquals("EOF|", new Lexer("@@EOF|EOF\\|EOF|").scan().get(0).lexeme());
        var annotation = new Lexer("@Doc").scan();
        assertEquals(Token.Type.AT, annotation.get(0).type());
        assertEquals(Token.Type.IDENT, annotation.get(1).type());
        assertEquals(Token.Type.PIPE_FORWARD, new Lexer("x |> f").scan().get(1).type());
        var raw = new Lexer("|\"old\"|").scan();
        assertEquals(Token.Type.STRING, raw.get(0).type());
        assertEquals("old", raw.get(0).lexeme());
        assertEquals(Token.Type.TEMPLATE_LITERAL, new Lexer("`old`").scan().get(0).type());
    }

    @Test void malformedAndUnsupportedRejectBeforeTokenPublication() {
        for (String input : new String[]{"@|x", "@@##|x#|", "@|x\\", "@@" + "#".repeat(65) + "|x|", "@@|x|", "@@bad tag|", "@@é|", "@@EOF"}) {
            var error = assertThrows(IllegalArgumentException.class, () -> new Lexer(input).scan());
            assertTrue(error.getMessage().contains("E_PIPE_TEMPLATE_"));
        }
        var error = assertThrows(IllegalArgumentException.class, () -> new Lexer("@|${}|").scan());
        assertTrue(error.getMessage().contains("empty template interpolation"));
        assertThrows(IllegalArgumentException.class, () -> new Lexer("@|${f(|\"raw\"|)}|").scan());
        assertThrows(IllegalArgumentException.class, () -> new Lexer("@|a\0b|").scan());
        assertThrows(IllegalArgumentException.class, () -> new Lexer("@|a\u202eb|").scan());
    }

    @Test void interpolatedTemplateUsesExistingAstLowering() {
        var tokens = new Lexer("@@EOF|left ${name} rightEOF|;").scan();
        assertEquals(Token.Type.TEMPLATE_LITERAL, tokens.get(0).type());
        assertEquals("left ${name} right", tokens.get(0).lexeme());
        assertEquals(Token.Type.SEMICOLON, tokens.get(1).type());
        Ast.Expr expected = new Ast.BinaryExpr("+",
                new Ast.BinaryExpr("+", new Ast.LiteralExpr("left "), new Ast.NameExpr("name")),
                new Ast.LiteralExpr(" right"));
        assertEquals(expected, Parser.parseInterpolatedExpression("@@EOF|left ${name} rightEOF|"));
        assertEquals(expected, Parser.parseInterpolatedExpression("`left ${name} right`"));
    }

    @Test void nestedModesAndBudget() {
        var outer = new Lexer("@@EOF|${@@X|} EOF| X|}EOF|;").scan();
        assertEquals(Token.Type.TEMPLATE_LITERAL, outer.get(0).type());
        assertEquals(Token.Type.SEMICOLON, outer.get(1).type());
        assertEquals(Token.Type.TEMPLATE_LITERAL, new Lexer("`${@@EOF|} EOF|}`").scan().get(0).type());
        assertThrows(IllegalArgumentException.class, () -> new Lexer("@|" + "${x}".repeat(1025) + "|").scan());
    }
}

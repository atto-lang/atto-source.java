package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

final class MutBangQualifierParityTest {
    private static List<Token.Type> kinds(String s) {
        return new Lexer(s).scan().stream().map(Token::type).toList();
    }

    @Test void exactSuffixAndTokenKinds() {
        for (String gap : List.of(" ", "\t", "\n", "\r\n", "\u000b", "\f")) {
            assertEquals(kinds("mut" + gap + "x"), kinds("mut!" + gap + "x"));
            assertEquals(kinds("borrow! mut" + gap + "x"), kinds("borrow! mut!" + gap + "x"));
        }
        for (String s : List.of("mut!x", "mut!! x", "mut!/*x*/ x", "mut!", "mut!\u00a0x")) {
            var error = assertThrows(IllegalArgumentException.class, () -> kinds(s), s);
            assertTrue(error.getMessage().contains("E_BANG_KEYWORD_WHITESPACE"), error::getMessage);
        }
        assertEquals(Token.Type.BANG, kinds("mut ! x").get(1));
        assertEquals(Token.Type.BANG_EQUAL, kinds("mut!=x").get(1));
        assertEquals(Token.Type.NEQ, kinds("mut!eq x").get(1));
        assertEquals(List.of(Token.Type.STRING, Token.Type.EOF), kinds("\"mut!x\""));
        assertEquals(kinds("42"), kinds("/* mut!! x */ 42"));
        var tokens = new Lexer("mut! x").scan();
        assertEquals("mut!", tokens.getFirst().lexeme());
        assertEquals(6, tokens.get(1).column());
    }

    private static String fixture(String path) throws Exception {
        return Files.readString(Path.of("src/test/resources/atto", path));
    }

    @Test void actualGuestAndExistingOwnershipControl() throws Exception {
        for (String file : List.of("mut-canonical", "scalar-mut-canonical")) {
            String plain = fixture("ownership-bang-v1/" + file + ".atto");
            String bang = plain.replace("mut ", "mut! ");
            assertNotEquals(plain, bang);
            for (String source : List.of(plain, bang)) {
                assertNotNull(OresCompiler.parseAndTypeCheck(source));
                var output = new java.io.ByteArrayOutputStream();
                try (Context context = Context.newBuilder(OresLanguage.ID)
                        .allowAllAccess(false).out(output).build()) {
                    context.eval(Source.newBuilder(OresLanguage.ID, source, "mut-parity.atto")
                            .mimeType(OresLanguage.MIME_TYPE).build());
                }
                assertEquals("42", output.toString(java.nio.charset.StandardCharsets.UTF_8)
                        .replace("\r\n", "\n"));
            }
        }
    }

    @Test void conflictingLoansRejectBothSpellings() throws Exception {
        String plain = fixture("canonical-formal-forwarding/canonical_formal_read_then_write_conflict.atto");
        for (String source : List.of(plain, plain.replace("mut ", "mut! "))) {
            assertNotNull(dev.oreslang.parser.Parser.parse(source));
            var e = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(source));
            String diagnostic = e.getMessage().toLowerCase(java.util.Locale.ROOT);
            assertTrue(diagnostic.contains("borrow") && !diagnostic.contains("parse error"), e::getMessage);
        }
    }
}

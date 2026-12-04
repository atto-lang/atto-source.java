package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Parser;
import dev.oreslang.parser.Token;
import org.junit.jupiter.api.Test;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class MacroSourceOffsetTest {
    private static Ast.MacroInvocationExpr invocation(Ast.Program program) {
        var fn = program.modules().stream().flatMap(m -> m.declarations().stream())
                .filter(Ast.FunctionDecl.class::isInstance)
                .map(Ast.FunctionDecl.class::cast).findFirst().orElseThrow();
        var ret = assertInstanceOf(Ast.ReturnStmt.class, fn.body().getFirst());
        return assertInstanceOf(Ast.MacroInvocationExpr.class, ret.value());
    }

    @Test
    void directParserEntriesPreserveAbsoluteMacroOffsetWithoutChangingLexerColumns() {
        for (String newline : List.of("\n", "\r\n")) {
            String source = "pub fnc main() -> int {" + newline
                    + "  /*😀*/ return expand! literal(const 42);" + newline + "}";
            int offset = source.indexOf("expand!");
            var token = new Lexer(source).scan().stream()
                    .filter(t -> t.lexeme().equals("expand")).findFirst().orElseThrow();
            assertEquals(offset, token.utf16Offset());
            assertEquals(2, token.line());
            assertEquals(17, token.column()); // UTF-16 column, preserved for adjacency.
            for (var program : List.of(Parser.parse(source), Parser.parseStrictAtto(source),
                    Parser.parseWithWarnings(source).program())) {
                var site = invocation(program).site();
                assertEquals(offset, site.utf16Offset());
                assertEquals(token.line(), site.line());
                assertEquals(token.column(), site.column());
                assertEquals(new SourceIdentityCoordinates.Position(2, 16),
                        new SourceIdentityCoordinateIndex(source).at(site.utf16Offset()));
            }
        }
    }

    @Test
    void callerSuppliedTokensDoNotEstablishDirectSourceProvenance() {
        String source = "pub fnc main() -> int { return expand! literal(const 42); }";
        var tokens = new Lexer(source).scan();
        assertTrue(tokens.stream().allMatch(t -> t.utf16Offset() >= 0));
        var site = invocation(new Parser(tokens).parseProgram()).site();
        assertEquals(Token.UNKNOWN_OFFSET, site.utf16Offset());
        assertEquals(Token.UNKNOWN_OFFSET, new Token(Token.Type.IDENT,"x",1,1).utf16Offset());
        assertEquals(-1, new Ast.SourceSite(1,1).utf16Offset());
        assertThrows(IllegalArgumentException.class, () -> new Ast.SourceSite(1,1,-2));
    }

    @Test
    void specialLexerTokensRetainRawStartOffsets() {
        String source = "\"😀\" #key " + (char)96 + "text" + (char)96 + " nb-select";
        var tokens = new Lexer(source).scan();
        assertEquals(List.of(Token.Type.STRING, Token.Type.SYMBOL_LITERAL, Token.Type.TEMPLATE_LITERAL,
                Token.Type.NB, Token.Type.SELECT, Token.Type.EOF),
                tokens.stream().map(Token::type).toList());
        assertEquals(List.of(0, source.indexOf('#'), source.indexOf((char)96),
                source.indexOf("nb-select"), source.indexOf("select"), source.length()),
                tokens.stream().map(Token::utf16Offset).toList());
    }
    @Test
    void standaloneOffsetConversion() {
        OffsetTokenCheck.main(new String[0]);
    }

    @Test
    void declarationPositionExpansionRetainsPrefixOffset() {
        String source = "/*😀*/ expand! emit(type User);";
        var decl = Parser.parse(source).modules().getFirst().declarations().getFirst();
        var invocation = assertInstanceOf(Ast.MacroInvocationDecl.class, decl);
        assertEquals(source.indexOf("expand!"), invocation.site().utf16Offset());
    }
    @Test
    void parsedSnapshotsRejectForeignAndEqualButUnboundSites() {
        String source = "pub fnc main() -> int { /*😀*/ return expand! literal(const 42); }";
        var first = Parser.parseWithSourceSnapshot(source);
        var second = Parser.parseWithSourceSnapshot(source);
        var site = invocation(first.program()).site();
        var other = invocation(second.program()).site();
        var forged = new Ast.SourceSite(site.line(), site.column(), site.utf16Offset());
        var snapshot = new SourceIdentityParsedSnapshot(first);
        assertSame(first.program(), snapshot.program());
        assertEquals(new SourceIdentityCoordinateIndex(source).at(source.indexOf("expand!")),
                snapshot.position(site));
        assertThrows(IllegalArgumentException.class, () -> snapshot.position(other));
        assertThrows(IllegalArgumentException.class, () -> snapshot.position(forged));
        assertThrows(IllegalArgumentException.class,
                () -> snapshot.position(invocation(Parser.parse(source)).site()));
        var ctx = snapshot.directContext(site,"pkg","src/main.atto","main()");
        assertEquals(snapshot.position(site).line(),ctx.line());
        assertEquals(snapshot.position(site).column(),ctx.column());
        var crlf = "pub fnc main() -> int {\r\n /*😀*/ return expand! literal(const 42);\r\n}";
        var lf = crlf.replace("\r\n","\n");
        var a = Parser.parseWithSourceSnapshot(crlf);
        var b = Parser.parseWithSourceSnapshot(lf);
        assertEquals(new SourceIdentityParsedSnapshot(a).directContext(invocation(a.program()).site(),"pkg","src/main.atto","main()").traceId(),
                new SourceIdentityParsedSnapshot(b).directContext(invocation(b.program()).site(),"pkg","src/main.atto","main()").traceId());
    }

    @Test
    void standaloneSnapshotAssociation() {
        dev.oreslang.parser.SourceSnapshotOffsetsCheck.main(new String[0]);
    }
    @Test
    void resolvedEvaluationChecksSiteMembershipBeforeInventoryMutation() {
        String source = "pub fnc main() -> int { return expand! literal(const 42); }";
        var parsed = Parser.parseWithSourceSnapshot(source);
        var snapshot = new SourceIdentityParsedSnapshot(parsed);
        var site = invocation(parsed.program()).site();
        var foreign = invocation(Parser.parseWithSourceSnapshot(source).program()).site();
        var registry = new SourceIdentityRegistry(16, 65536);
        var adapter = new SourceIdentityMacroValues(registry);
        var binding = SourceIdentityMacroValues.Binding.FILE_ID;
        var args = List.<SourceIdentityMacroValues.Argument>of();
        assertThrows(IllegalArgumentException.class, () -> snapshot.evaluateResolved(
                adapter, binding, foreign, "pkg", "src/main.atto", null, null, args));
        assertEquals(0, registry.size());
        var result = snapshot.evaluateResolved(adapter, binding, site,
                "pkg", "src/main.atto", null, null, args);
        assertEquals(SourceIdentityMacroValues.UuidValue.from(
                SourceIdentityV1.generate(SourceIdentityV1.Domain.FILE, "pkg", "src/main.atto")), result);
        assertEquals(1, registry.size());
    }
}

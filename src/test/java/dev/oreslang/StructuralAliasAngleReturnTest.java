package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

final class StructuralAliasAngleReturnTest {
    private static List<Ast.FunctionDecl> functions(Ast.Program p) {
        return p.modules().stream().flatMap(m -> m.declarations().stream())
                .filter(Ast.FunctionDecl.class::isInstance)
                .map(Ast.FunctionDecl.class::cast).toList();
    }

    @Test
    void sharedAliasResolvesThroughBothHeadersInOrdinaryChecker() {
        String src = """
                type x = {foo: string};
                fnc suffix(): x { return record {foo: "hello"}; }
                fnc <x> prefix() { return record {foo: "hello"}; }
                fnc <x> identity(x value) { return value; }
                fnc main(): string { return identity(prefix()).foo; }
                """;
        var functions = functions(Parser.parse(src));
        assertEquals("x", functions.get(0).returnType().name());
        assertEquals(functions.get(0).returnType(), functions.get(1).returnType());
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(src));
    }

    @Test
    void canonicalAttoBareRecordLiteralRoundtrip() {
        String src = """
                type x = {foo: string};
                fnc suffix(): x { return {foo: "hello"}; }
                fnc <x> prefix() { return {foo: "hello"}; }
                fnc <x> identity(x value) { return value; }
                fnc main(): string { return identity(prefix()).foo; }
                """;
        var functions = functions(Parser.parseVersionedAtto(src, 2));
        assertEquals(functions.get(0).returnType(), functions.get(1).returnType());
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckVersionedAtto(src, 2));
    }

    @Test
    void malformedAndDuplicateHeadersFailAtParserBoundary() {
        for (String decl : List.of(
                "fnc <> make() { return 1; }",
                "fnc <int make() { return 1; }",
                "fnc <int,string> make() { return 1; }",
                "fnc <int> make(): int { return 1; }",
                "fnc <int> make() -> int { return 1; }",
                "actor fnc <int> make() { return 1; }")) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(decl), decl);
        }
    }

    @Test
    void invalidStructuralReturnsFailThroughExistingChecker() {
        for (String decl : List.of(
                "fnc <x> make() { return record {bar: \"hello\"}; }",
                "fnc <x> make() { return record {foo: 42}; }",
                "fnc make(): x { return record {foo: 42}; }",
                "fnc <Missing> make() { return record {foo: \"hello\"}; }",
                "fnc <x> make() {}")) {
            String src = "type x = {foo: string};\n" + decl;
            assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(src), decl);
        }
    }

    @Test
    void scalarAndLegacyReturnFirstRemainDistinctSpellings() {
        String src = """
                fnc <int> angle() { return 42; }
                fnc suffix(): int { return 42; }
                fnc int <- legacy() { return 42; }
                fnc main(): int { return angle(); }
                """;
        var functions = functions(Parser.parse(src));
        assertEquals(functions.get(0).returnType(), functions.get(1).returnType());
        assertEquals(functions.get(0).returnType(), functions.get(2).returnType());
        assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheck(src));
    }
}

package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.compiler.SourceIdentityMacroValues.Binding.*;

final class MacroIdentityScalarExpansionTest {
    private static List<Ast.MacroDecl> macros(Ast.Program program) {
        return program.modules().stream().flatMap(m -> m.declarations().stream())
                .filter(Ast.MacroDecl.class::isInstance).map(Ast.MacroDecl.class::cast).toList();
    }
    private static Object returnedLiteral(Ast.Program program, String name) {
        var fn = program.modules().stream().flatMap(m -> m.declarations().stream())
                .filter(Ast.FunctionDecl.class::isInstance).map(Ast.FunctionDecl.class::cast)
                .filter(f -> f.name().equals(name)).findFirst().orElseThrow();
        return assertInstanceOf(Ast.LiteralExpr.class,
                assertInstanceOf(Ast.ReturnStmt.class, fn.body().getFirst()).value()).value();
    }
    @Test
    void enrolledScalarsEmitLiteralAstThroughNormalMacroResolution() {
        String source = """
                define macro gen_file_name() -> Syntax<Expr> { return intrinsic(); }
                define macro gen_file_path() -> Syntax<Expr> { return intrinsic(); }
                define macro gen_line_number() -> Syntax<Expr> { return intrinsic(); }
                define macro gen_column_number() -> Syntax<Expr> { return intrinsic(); }
                fnc name() -> String { return expand! gen_file_name(); }
                fnc path() -> String { return expand! gen_file_path(); }
                fnc line() -> int { return expand! gen_line_number(); }
                fnc column() -> int {
                    /*😀*/ return expand! gen_column_number();
                }
                """;
        for (String text : List.of(source, source.replace("\n", "\r\n"))) {
            var snapshot = new SourceIdentityParsedSnapshot(Parser.parseWithSourceSnapshot(text));
            var program = snapshot.program();
            var declarations = macros(program);
            assertEquals(4, declarations.size());
            assertThrows(IllegalArgumentException.class, () -> MacroExpander.expand(program));
            var kinds = List.of(FILE_NAME, FILE_PATH, LINE, COLUMN);
            var entries = new ArrayList<SourceIdentityScalarBindings.Entry<Ast.MacroDecl>>();
            for (int i = 0; i < kinds.size(); i++)
                entries.add(new SourceIdentityScalarBindings.Entry<>(declarations.get(i), kinds.get(i)));
            var registry = new SourceIdentityRegistry(8, 65536);
            var adapter = new SourceIdentityMacroValues(registry);
            // Explicit trusted-compiler fixture enrollment, not production library authentication.
            var scalar = new SourceIdentityScalarExpansion(snapshot, "pkg", "src/main.atto", adapter, entries);
            var expanded = MacroExpander.expand(program, scalar);
            assertTrue(macros(expanded).isEmpty());
            assertEquals("main.atto", returnedLiteral(expanded, "name"));
            assertEquals("src/main.atto", returnedLiteral(expanded, "path"));
            assertEquals(7L, returnedLiteral(expanded, "line"));
            assertEquals(18L, returnedLiteral(expanded, "column"));
            assertEquals(0, registry.size());
            var foreign = new SourceIdentityParsedSnapshot(Parser.parseWithSourceSnapshot(text));
            assertThrows(IllegalArgumentException.class,
                    () -> MacroExpander.expand(foreign.program(), scalar));
            assertThrows(IllegalArgumentException.class,
                    () -> new SourceIdentityScalarExpansion(foreign, "pkg", "src/main.atto", adapter, entries));
            assertThrows(IllegalArgumentException.class,
                    () -> new SourceIdentityScalarExpansion(snapshot, "pkg", "src/main.atto", adapter,
                            List.of(new SourceIdentityScalarBindings.Entry<>(declarations.getFirst(), TRACE))));
        }
    }

    @Test
    void userMacroOfSameNameDoesNotAcquireIntrinsicBinding() {
        var program = Parser.parse("""
                define macro gen_file_name() -> Syntax<Expr> { return quote("user"); }
                fnc main() -> String { return expand! gen_file_name(); }
                """);
        assertEquals("user", returnedLiteral(MacroExpander.expand(program), "main"));
    }

    @Test
    void standaloneDeclarationEnrollment() {
        SourceIdentityScalarBindingsCheck.main(new String[0]);
    }
}

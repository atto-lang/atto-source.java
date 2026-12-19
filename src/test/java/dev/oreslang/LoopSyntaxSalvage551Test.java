package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Current-main recovery of the original #551 loop AST regression. */
final class LoopSyntaxSalvage551Test {
    private static Ast.Stmt first(String body) {
        var program = Parser.parse("pub routine main(): void {\n" + body + "\n}");
        var main = (Ast.FunctionDecl) program.modules().getFirst().declarations().getFirst();
        return main.body().getFirst();
    }

    @Test
    void conditionalWhileUsesExistingForNode() {
        for (String source : new String[]{
                "while true { break; }", "while (true) { break; }",
                "while true do break; done"}) {
            var loop = assertInstanceOf(Ast.ForStmt.class, first(source));
            assertNull(loop.initializer());
            assertNull(loop.update());
            assertNotNull(loop.condition());
            assertEquals(1, loop.body().size());
            assertInstanceOf(Ast.BreakStmt.class, loop.body().getFirst());
        }
    }

    @Test
    void unconditionalSpellingsUseExistingLoopNode() {
        for (String source : new String[]{
                "loop { break; }", "loop do break; done",
                "for { break; }", "for do break; done"}) {
            assertInstanceOf(Ast.LoopStmt.class, first(source));
        }
    }

    @Test
    void lexicalBlockRemainsDistinct() {
        assertInstanceOf(Ast.BlockStmt.class, first("block { const x = 1; }"));
    }

    @Test
    void missingWhileConditionOrTerminatorRejected() {
        assertThrows(IllegalArgumentException.class, () -> first("while { break; }"));
        assertThrows(IllegalArgumentException.class, () -> first("while true do break;"));
    }
}

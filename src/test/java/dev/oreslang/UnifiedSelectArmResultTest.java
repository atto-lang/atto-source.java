package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

final class UnifiedSelectArmResultTest {
    @Test
    void annotationIsPayloadTypeAndDoesNotChangeFutureCarrier() {
        var parsed = Parser.parse("""
                fnc pending(): Future<int> {
                    return select over
                        default: (: int) -> 42
                    end;
                }
                """);
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
        var select = assertInstanceOf(Ast.SelectExpr.class,
                ((Ast.ReturnStmt) fn.body().getFirst()).value());
        assertEquals(Ast.WaitMode.NONBLOCKING, select.select().mode());
        assertEquals("int", select.armResultTypes().getFirst().orElseThrow().name());
        assertDoesNotThrow(() -> TypeChecker.check(parsed));
    }

    @Test
    void allResultSpellingsPreserveAwaitedPayloadAndBlockReturnScope() throws Exception {
        String program = """
                pub suspends fnc main(): void {
                    val a = await select over default: (: int) -> 41 end;
                    val b = await select over default: (=> int) -> 41 end;
                    val c = await select over default: -> <int> 41 end;
                    val d = await select over default: -> 40 + 1 as <int> end;
                    val e = await select over default: -> { return 41; } as <int> end;
                    stdio.println(a + 1);
                    stdio.println(b + 1);
                    stdio.println(c + 1);
                    stdio.println(d + 1);
                    stdio.println(e + 1);
                    return;
                }
                """;
        var typed = TypeChecker.check(Parser.parse(program));
        OwnershipChecker.check(typed);
        var output = new ByteArrayOutputStream();
        var guest = Source.newBuilder(OresLanguage.ID, program, "unified-select-result.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context ctx = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            ctx.eval(guest);
        }
        assertEquals("42\n42\n42\n42\n42",
                output.toString(StandardCharsets.UTF_8).trim().replace("\r", ""));
    }

    @Test
    void typedReadBindingAndPayloadAnnotationRemainDistinct() {
        var parsed = Parser.parse("""
                fnc pending(Future<int> f): Future<int> {
                    return select over
                        when await f: int x (: int) -> x,
                        default: (=> int) -> 0
                    end;
                }
                """);
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
        var select = assertInstanceOf(Ast.SelectExpr.class,
                ((Ast.ReturnStmt) fn.body().getFirst()).value());
        assertEquals("int", select.select().arms().getFirst().bindingType().name());
        assertEquals("int", select.armResultTypes().getFirst().orElseThrow().name());
        assertDoesNotThrow(() -> TypeChecker.check(parsed));
    }

    @Test
    void incompatiblePayloadsAndImplicitCarrierErasureAreRejected() {
        for (String arm : new String[]{
                "default: (: int) -> true",
                "default: (=> int) -> true",
                "default: -> <int> true",
                "default: -> true as <int>",
                "default: -> <void> 42"
        }) {
            var parsed = assertDoesNotThrow(() -> Parser.parse(
                    "fnc f(): Future<int> { return select over " + arm + " end; }"), arm);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed), arm);
        }
        var parsed = Parser.parse("fnc f(): int { return select over default: (: int) -> 42 end; }");
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed));
    }

    @Test
    void malformedAndDuplicateResultClausesFailAtParseBoundary() {
        for (String arm : new String[]{
                "default: (: ) -> 42",
                "default: (=> int -> 42",
                "default: (: int) -> <int> 42",
                "default: (=> int) -> 42 as <int>",
                "default: -> 42 as <int> as <int>",
                "default: -> 42 as <int"
        }) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                    "fnc f(): Future<int> { return select over " + arm + " end; }"), arm);
        }
    }
}

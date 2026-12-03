package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.ReturnCleanupChecker;
import org.junit.jupiter.api.Test;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

final class UnifiedValueArmResultTest {
    @Test
    void mixedClausesPreserveLexicalArmResultAndGuestOutput() throws Exception {
        String program = """
                fnc classify(int x): int {
                    val int result = match x over
                        on 0 (: int) -> 3,
                        on 1 (=> int) -> 4,
                        on 2 -> <int> 5,
                        on 3 -> 6 as <int>,
                        on 4 -> { return 7; } as <int>,
                        on _ -> 8
                    end;
                    return result + 100;
                }
                pub fnc main(): void {
                    stdio.println(classify(0));
                    stdio.println(classify(1));
                    stdio.println(classify(2));
                    stdio.println(classify(3));
                    stdio.println(classify(4));
                    stdio.println(classify(5));
                    return;
                }
                """;
        var typed = TypeChecker.check(Parser.parse(program));
        OwnershipChecker.check(typed);
        ReturnCleanupChecker.check(typed);
        var output = new ByteArrayOutputStream();
        var guest = Source.newBuilder(OresLanguage.ID, program, "unified-arm-result.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context ctx = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            ctx.eval(guest);
        }
        assertEquals("103\n104\n105\n106\n107\n108",
                output.toString(StandardCharsets.UTF_8).trim().replace("\r", ""));
    }

    @Test
    void groupedGuardAndBlockResultAreRetainedInAst() {
        var parsed = Parser.parse("""
                fnc f(int x): int {
                    return match first x over
                        on n when n > 0 (: int) -> n,
                        on _ -> { return 0; } as <int>
                    end;
                }
                """);
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
        var match = assertInstanceOf(Ast.MatchExpr.class,
                ((Ast.ReturnStmt) fn.body().getFirst()).value());
        for (var arm : match.arms()) assertEquals("int", arm.resultType().name());
        assertNotNull(match.arms().getFirst().guard());
        assertDoesNotThrow(() -> TypeChecker.check(parsed));
    }

    @Test
    void treeShakingRetainsArmContractsAndSelectionMode() {
        var parsed = Parser.parse("""
                pub fnc main(): int {
                    val int m = match first 1 over
                        on 1 (: int) -> 40,
                        on _ (=> int) -> 0
                    end;
                    val pending = select over
                        default: -> 2 as <int>
                    end;
                    return m;
                }
                """);
        var checked = TypeChecker.check(parsed);
        var shaken = dev.oreslang.compiler.TreeShaker.shake(checked,
                dev.oreslang.compiler.BuildOptions.executable()).program();
        var fn = shaken.modules().stream().flatMap(module -> module.declarations().stream())
                .filter(declaration -> declaration instanceof Ast.FunctionDecl f && f.name().equals("main"))
                .map(declaration -> (Ast.FunctionDecl) declaration).findFirst().orElseThrow();
        var matched = assertInstanceOf(Ast.MatchExpr.class,
                ((Ast.BindingStmt) fn.body().get(0)).initializer());
        assertTrue(matched.first());
        assertEquals("int", matched.arms().getFirst().resultType().name());
        var selected = assertInstanceOf(Ast.SelectExpr.class,
                ((Ast.BindingStmt) fn.body().get(1)).initializer());
        assertEquals(Ast.WaitMode.NONBLOCKING, selected.select().mode());
        assertEquals("int", selected.armResultTypes().getFirst().orElseThrow().name());
        assertDoesNotThrow(() -> TypeChecker.check(shaken));
    }

    @Test
    void namedWildcardRetainsSubjectAndResultAnnotation() {
        var parsed = Parser.parse("""
                fnc f(string x): string {
                    return match x over
                        on "foo" (: string) -> "bar",
                        on _ as y (=> string) -> y
                    end;
                }
                """);
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
        var match = assertInstanceOf(Ast.MatchExpr.class,
                ((Ast.ReturnStmt) fn.body().getFirst()).value());
        var binding = assertInstanceOf(Ast.BindingPattern.class, match.arms().getLast().pattern());
        assertEquals("y", binding.name());
        assertEquals("string", match.arms().getLast().resultType().name());
        assertDoesNotThrow(() -> TypeChecker.check(parsed));
    }

    @Test
    void invalidResultContractsFailAtTypeBoundaryNotParser() {
        for (String arm : new String[]{
                "on _ (: int) -> true",
                "on _ (=> int) -> true",
                "on _ -> <int> true",
                "on _ -> true as <int>",
                "on _ -> <void> 42",
                "on _ -> <bool> true"
        }) {
            String program = "fnc f(int x): int { return match<int> x over " + arm + " end; }";
            var parsed = assertDoesNotThrow(() -> Parser.parse(program), arm);
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed), arm);
        }
    }

    @Test
    void duplicateAndMalformedResultClausesFailAtParserBoundary() {
        for (String arm : new String[]{
                "on _ (: ) -> 42",
                "on _ (=> int -> 42",
                "on _ (: int) -> <int> 42",
                "on _ (=> int) -> 42 as <int>",
                "on _ -> 42 as <int> as <int>",
                "on _ -> 42 as <int"
        }) {
            String program = "fnc f(int x): int { return match x over " + arm + " end; }";
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(program), arm);
        }
    }

    @Test
    void typedArmDoesNotAuthorizeProceduralResultSyntax() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                fnc f(int x): int {
                    do match x over
                        on _ (: int) -> { return 42; }
                    end
                }
                """));
    }
}

package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.BuildOptions;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.TreeShaker;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.api.Test;

import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** Regression for lexical result metadata on surviving tree-shaken arms. */
final class ValueArmTreeShaker458Test {
    @Test
    void disjointMatchPreservesArmResultTypes() {
        assertRetained("""
                pub fnc classify(int x): int {
                    return match<int> x over
                        on 0 (: int) -> 3,
                        on _ -> <int> 7
                    end;
                }
                """, false);
    }

    @Test
    void firstMatchPreservesModeGuardAndBlockResultType() {
        assertRetained("""
                pub fnc classify(int x): int {
                    return match first x over
                        on n when n > 0 (: int) -> 42,
                        on _ -> { return 0; } as <int>
                    end;
                }
                """, true);
    }

    @Test
    void strictWidthStillRejectsUnprovenPatternResult() {
        var failure = assertThrows(IllegalArgumentException.class, () ->
                OresCompiler.parseAndTypeCheckStrictAtto("""
                        pub fnc classify(int x): int {
                            return match first x over
                                on n when n > 0 (: int) -> n,
                                on _ -> { return 0; } as <int>
                            end;
                        }
                        """));
        assertTrue(failure.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"),
                failure::getMessage);
    }

    @Test
    void namedResultTypeDependenciesSurviveExecutablePruning() {
        var parsed = Parser.parse("""
                type MatchOnly = string;
                type SelectOnly = string;
                type Unused = string;
                pub fnc main(): void {
                    val value = match true over
                        on true (: MatchOnly) -> "m",
                        on false (=> MatchOnly) -> "n"
                    end;
                    val pending = select over default: -> "s" as <SelectOnly> end;
                    stdio.println(value);
                    return;
                }
                """);
        var checked = TypeChecker.check(parsed);
        var result = TreeShaker.shake(checked, BuildOptions.executable());
        assertTrue(result.retained(Parser.ROOT_MODULE + ".MatchOnly"));
        assertTrue(result.retained(Parser.ROOT_MODULE + ".SelectOnly"));
        assertTrue(result.removed(Parser.ROOT_MODULE + ".Unused"));
        assertDoesNotThrow(() -> TypeChecker.check(result.program()));
    }

    private static void assertRetained(String source, boolean first) {
        Ast.Program checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
        assertShape(checked, first);
        var result = OresCompiler.compileForBuildStrictAtto(source, BuildOptions.library(Map.of()));
        assertShape(result.program(), first);
        var readmitted = TypeChecker.checkTypesWithDiagnostics(result.program(), true);
        OwnershipChecker.check(readmitted.program(), readmitted.shortInferredAliases());
        assertShape(readmitted.program(), first);
    }

    private static void assertShape(Ast.Program program, boolean first) {
        var fn = program.modules().stream()
                .flatMap(module -> module.declarations().stream())
                .filter(Ast.FunctionDecl.class::isInstance)
                .map(Ast.FunctionDecl.class::cast)
                .filter(declaration -> declaration.name().equals("classify"))
                .findFirst().orElseThrow();
        var returned = assertInstanceOf(Ast.ReturnStmt.class, fn.body().getFirst());
        var match = assertInstanceOf(Ast.MatchExpr.class, returned.value());
        assertEquals(first, match.first());
        assertEquals(2, match.arms().size());
        for (var arm : match.arms()) {
            assertNotNull(arm.resultType());
            assertEquals("int", arm.resultType().name());
        }
        if (first) assertNotNull(match.arms().getFirst().guard());
    }
}

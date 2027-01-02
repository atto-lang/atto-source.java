package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.ReturnCleanupChecker;
import dev.oreslang.types.TypeChecker;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class QualifiedEnumCopyFieldGuestTest {
    private static final String DECL = """
            define enum M { Run { id: int, name: string }, Stop }
            """;

    private static void check(String source) {
        Ast.Program typed = TypeChecker.check(Parser.parse(source));
        OwnershipChecker.check(typed);
        ReturnCleanupChecker.check(typed);
    }

    private static String execute(String source) throws Exception {
        check(source);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Source guest = Source.newBuilder(OresLanguage.ID, source, "qualified-enum-fields.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(out).build()) {
            context.eval(guest);
        }
        return out.toString(StandardCharsets.UTF_8).trim().replace("\r", "");
    }

    @Test void qualifiedCopyFieldsExecuteWithOrderIndependentProjection() throws Exception {
        assertEquals("42\n7\n0", execute(DECL + """
                fnc value(M msg): int {
                    return match msg over
                        on M.Run { name, id } -> id + 1;
                        on M.Stop -> 0;
                    end
                }
                fnc subset(M msg): int {
                    return match msg over
                        on M.Run { id } -> id;
                        on M.Stop -> 0;
                    end
                }
                pub fnc main(): void {
                    stdio.println(value(M.Run(infer record { id: 41, name: "ok" })));
                    stdio.println(subset(M.Run(infer record { id: 7, name: "other" })));
                    stdio.println(value(M.Stop));
                    return;
                }
                """));
    }

    @Test void namedFieldsUseExistingRecordPatternAst() {
        var parsed = Parser.parse(DECL + """
                fnc value(M msg): int {
                    return match msg over
                        on M.Run { name, id } -> id;
                        on M.Stop -> 0;
                    end
                }
                """);
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getLast();
        var matched = (Ast.MatchExpr) ((Ast.ReturnStmt) fn.body().getFirst()).value();
        var ctor = assertInstanceOf(Ast.ConstructorPattern.class, matched.arms().getFirst().pattern());
        var fields = assertInstanceOf(Ast.RecordPattern.class, ctor.arguments().getFirst());
        assertEquals("M.Run", ctor.constructor());
        assertEquals(List.of("name", "id"), fields.fields().stream().map(Ast.RecordFieldPattern::name).toList());
        assertFalse(fields.structural());
    }

    @Test void nullaryBlockArmsRemainUnambiguous() throws Exception {
        assertEquals("0", execute("""
                define enum N { Stop }
                fnc value(N msg): int {
                    return match msg over {
                        on N.Stop { return 0; }
                    };
                }
                pub fnc main(): void {
                    stdio.println(value(N.Stop));
                    return;
                }
                """));
    }

    private static String matching(String arms) {
        return DECL + "fnc value(M msg): int { return match msg over\n"
                + arms + "\nend\n}";
    }

    @Test void unknownAndDuplicateFieldsReject() {
        assertThrows(IllegalArgumentException.class, () -> check(matching(
                "on M.Run { missing } -> 1; on M.Stop -> 0;")));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(matching(
                "on M.Run { id, id } -> 1; on M.Stop -> 0;")));
    }

    @Test void foreignCaseAndNullaryProjectionReject() {
        assertThrows(IllegalArgumentException.class, () -> check("define enum Other { Run { id: int } }\n"
                + matching("on Other.Run { id } -> id; on M.Stop -> 0;")));
        assertThrows(IllegalArgumentException.class, () -> check(matching(
                "on M.Run { id } -> id; on M.Stop { id } -> 0;")));
    }

    @Test void missingCaseAndGuardedCoverageReject() {
        assertThrows(IllegalArgumentException.class, () -> check(matching(
                "on M.Run { id } -> id;")));
        assertThrows(IllegalArgumentException.class, () -> check(matching(
                "on M.Run { id } when id == 1 -> id; on M.Stop -> 0;")));
    }

    @Test void duplicateCaseAfterIrrefutableFieldBindingRejects() {
        assertThrows(IllegalArgumentException.class, () -> check(matching(
                "on M.Run { id } -> id; on M.Run { name } -> 1; on M.Stop -> 0;")));
    }

    @Test void anOwningFieldIsReadButNotTaken() {
        String take = """
                define enum B { Run { data: Bytes }, Stop }
                fnc keep(rebind Bytes data): Bytes { return data; }
                fnc value(B msg): int {
                    return match msg over
                        on B.Run { data } -> %s;
                        on B.Stop -> 0;
                    end
                }
                """;
        check(take.formatted("1"));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> check(take.formatted("keep(take! data).size()")));
        assertTrue(refused.getMessage().contains("match take!"), refused.getMessage());
    }

    @Test void armBindingCannotEscapeItsScope() {
        assertThrows(IllegalArgumentException.class, () -> check(matching(
                "on M.Run { id } -> id; on M.Stop -> id;")));
    }
}

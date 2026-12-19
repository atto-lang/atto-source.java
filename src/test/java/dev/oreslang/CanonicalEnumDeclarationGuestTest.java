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

final class CanonicalEnumDeclarationGuestTest {
    private static final String CANONICAL = "define enum Light { Red, Green, Yellow }\n";
    private static final String LEGACY = "define enum Light as Red, Green, Yellow end\n";

    private static Ast.EnumDecl declaration(String source) {
        return assertInstanceOf(Ast.EnumDecl.class,
                Parser.parse(source).modules().getFirst().declarations().getFirst());
    }

    private static void check(String source) {
        Ast.Program typed = TypeChecker.check(Parser.parse(source));
        OwnershipChecker.check(typed);
        ReturnCleanupChecker.check(typed);
    }

    private static String execute(String source) throws Exception {
        check(source);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source guest = Source.newBuilder(OresLanguage.ID, source, "canonical-enum.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(guest);
        }
        return output.toString(StandardCharsets.UTF_8).trim().replace("\r", "");
    }

    @Test void canonicalAndLegacyNullaryDeclarationsHaveIdenticalAst() {
        assertEquals(declaration(LEGACY), declaration(CANONICAL));
        assertEquals(List.of(1, 2, 3), declaration(CANONICAL).cases().stream()
                .map(Ast.EnumCase::tag).toList());
    }

    @Test void canonicalPayloadsUseExistingRecordTypeAst() {
        String canonical = "define enum M { Reset { reset: int }, Delta { delta: int }, Ready }";
        String legacy = "define enum M as Reset: { reset: int }, Delta: { delta: int }, Ready end";
        assertEquals(declaration(legacy), declaration(canonical));
        assertEquals(java.util.Set.of("reset"), declaration(canonical).cases().getFirst()
                .payload().recordMembers().keySet());
    }

    @Test void bothDeclarationsExecuteAllNominalMatchArms() throws Exception {
        String body = """
                fnc next(Light value): Light {
                    return match value over
                        on Light.Red -> Light.Green;
                        on Light.Green -> Light.Yellow;
                        on Light.Yellow -> Light.Red;
                    end
                }
                pub fnc main(): void {
                    stdio.println(next(Light.Red) == Light.Green);
                    stdio.println(next(Light.Green) == Light.Yellow);
                    stdio.println(next(Light.Yellow) == Light.Red);
                    return;
                }
                """;
        assertEquals("true\ntrue\ntrue", execute(CANONICAL + body));
        assertEquals("true\ntrue\ntrue", execute(LEGACY + body));
    }

    @Test void malformedCanonicalCasesFailBeforeLowering() {
        for (String bad : List.of(
                "define enum M {}",
                "define enum M { Run, Run }",
                "define enum M { Run Ready }",
                "define enum M { Run { id: int, id: int } }",
                "define enum M { Run = 44 }",
                "define enum M { Run: int }",
                "define enum M { Run,",
                "define enum M { Run { x: int } | int }")) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(bad), bad);
        }
    }

    @Test void implicitTagsDoNotChangeLegacyExplicitTags() {
        assertEquals(List.of(7, 8, 12), declaration(
                "define enum M as First = 7, Second, Third = 12 end").cases().stream()
                .map(Ast.EnumCase::tag).toList());
    }

    @Test void canonicalCaseCountIsBounded() {
        String cases = java.util.stream.IntStream.range(0, 4096)
                .mapToObj(i -> "C" + i).collect(java.util.stream.Collectors.joining(","));
        assertEquals(4096, declaration("define enum M {" + cases + "}").cases().size());
        assertThrows(IllegalArgumentException.class,
                () -> Parser.parse("define enum M {" + cases + ",Overflow}"));
    }

    @Test void canonicalEnumsRetainExhaustivenessAndNominalIdentity() {
        assertThrows(IllegalArgumentException.class, () -> check(CANONICAL + """
                fnc next(Light value): Light {
                    return match value over
                        on Light.Red -> Light.Green;
                        on Light.Green -> Light.Yellow;
                    end
                }
                """));
        assertThrows(IllegalArgumentException.class, () -> check(CANONICAL + """
                define enum Other { Red }
                fnc wrong(): Light { return Other.Red; }
                """));
    }
}

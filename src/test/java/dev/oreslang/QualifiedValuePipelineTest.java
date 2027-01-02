package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class QualifiedValuePipelineTest {
    @TempDir Path directory;

    private static final String LIBRARY = """
            define pub module stages as
              pub fnc add(int value, int extra) -> int { return value + extra; }
              pub fnc twice(int value) -> int { return value * 2; }
              pub fnc map(int value, Fnc<int, int> transform) -> int { return transform(value); }
            end
            """;

    private Path guest(String body) throws Exception {
        Files.writeString(directory.resolve("stages.atto"), LIBRARY);
        Path file = directory.resolve("main.atto");
        Files.writeString(file, "import module stages as transforms from \"./stages.atto\";\n" + body);
        return file;
    }

    @Test void importedNamespaceAppliesThePipedValueAsItsFirstArgument() throws Exception {
        Path file = guest("""
                pub fnc main() -> int {
                  return 10 |> transforms.add(11) |> transforms.map(|n| -> n * 2);
                }
                """);
        LinkedProgramRunner.validate(file, Map.of());
        var error = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), error).exitStatus(), error.toString());
    }

    @Test void bareQualifiedStageAndReverseApplicationKeepTheSameArgumentContract() throws Exception {
        Path file = guest("""
                pub fnc main() -> int {
                  return transforms.twice <| transforms.add(11) <| 10;
                }
                """);
        LinkedProgramRunner.validate(file, Map.of());
        var error = new ByteArrayOutputStream();
        assertEquals(42, LinkedProgramRunner.runWithExitStatus(file, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), error).exitStatus(), error.toString());
    }

    @Test void qualifierResolutionDoesNotAdmitDynamicMemberStages() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                "pub fnc main() -> int { return 41 |> object.add(1); }"));
        Path shadowed = guest("""
                define class Dynamic as
                  pub add(int value, int extra) -> int { return value + extra; }
                end
                pub fnc main() -> int {
                  val transforms = new Dynamic();
                  return 41 |> transforms.add(1);
                }
                """);
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(shadowed, Map.of()));
        Path wrongArity = guest("""
                pub fnc main() -> int {
                  return 42 |> transforms.add();
                }
                """);
        assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(wrongArity, Map.of()));
    }

    @Test void importedFactorySyntaxParsesWithoutInventingADeclaration() {
        Ast.Program ast = Parser.parse("""
                import module stages as s from "./stages.atto";
                pub fnc main() -> int {
                  return 42 |> s.map(|n| -> n);
                }
                """);
        Ast.FunctionDecl main = (Ast.FunctionDecl) ast.modules().getFirst().declarations().getFirst();
        Ast.CallExpr stage = assertInstanceOf(Ast.CallExpr.class,
                ((Ast.ReturnStmt) main.body().getFirst()).value());
        assertEquals(Ast.CallOrigin.VALUE_PIPE_ARGUMENT, stage.origin());
        assertEquals(new Ast.MemberExpr(new Ast.NameExpr("s"), "map"), stage.callee());
        assertEquals(new Ast.LiteralExpr(42L), stage.arguments().getFirst());
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("""
                        import module stages as s from "./stages.atto";
                        pub fnc main() -> int { return 42 |> s.map(|n| -> n); }
                        """));
    }
}

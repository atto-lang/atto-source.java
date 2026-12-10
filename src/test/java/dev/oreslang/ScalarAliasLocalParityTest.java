package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Common scalar subset with LLVM #2021. Actual Java parser/checker, not a mock. */
final class ScalarAliasLocalParityTest {
    @TestFactory
    List<DynamicTest> scalarAliasAdmission() {
        var tests = new ArrayList<DynamicTest>();
        for (String spelling : List.of("declare type", "define type")) {
            for (String type : List.of("int", "bool")) {
                for (boolean transitive : List.of(false, true)) {
                    String declarations = transitive
                        ? spelling + " BaseScalar = " + type + ";\n"
                            + spelling + " LocalScalar = BaseScalar;\n"
                        : spelling + " LocalScalar = " + type + ";\n";
                    String good = type.equals("int") ? "42" : "true";
                    String bad = type.equals("int") ? "true" : "42";
                    String label = spelling + "/" + type + "/transitive=" + transitive;
                    String accepted = declarations + "pub fnc main(): int { const item: LocalScalar = "
                        + good + "; return 1; }\n";
                    String rejected = declarations + "pub fnc main(): int { const item: LocalScalar = "
                        + bad + "; return 1; }\n";
                    tests.add(DynamicTest.dynamicTest(label + "/accept", () ->
                        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(accepted)), accepted)));
                    tests.add(DynamicTest.dynamicTest(label + "/reject", () ->
                        {
                            var parsed = assertDoesNotThrow(() -> Parser.parse(rejected), rejected);
                            assertThrows(IllegalArgumentException.class,
                                () -> TypeChecker.check(parsed), rejected);
                        }));
                }
            }
        }
        tests.add(DynamicTest.dynamicTest("unknown alias rejects", () ->
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(
                "pub fnc main(): int { const item: MissingScalar = 1; return 1; }")))));
        tests.add(DynamicTest.dynamicTest("complete alias AST equivalence", () ->
            assertEquals(Parser.parse("declare pub type LocalScalar = int;"),
                Parser.parse("define pub type LocalScalar = int;"))));
        tests.add(DynamicTest.dynamicTest("module complete alias", () ->
            assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(
                "define module api as declare pub type LocalScalar = bool; "
                + "pub fnc main(): int { const item: LocalScalar = true; return 1; } end")))));
        tests.add(DynamicTest.dynamicTest("reject refinement instead of erasure", () ->
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                "declare type LocalScalar = int with min 0;")))));
        assertEquals(20, tests.size());
        return tests;
    }
}

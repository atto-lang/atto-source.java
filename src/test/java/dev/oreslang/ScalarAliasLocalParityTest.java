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
                        assertThrows(IllegalArgumentException.class,
                            () -> TypeChecker.check(Parser.parse(rejected)), rejected)));
                }
            }
        }
        tests.add(DynamicTest.dynamicTest("unknown alias rejects", () ->
            assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(
                "pub fnc main(): int { const item: MissingScalar = 1; return 1; }")))));
        assertEquals(17, tests.size());
        return tests;
    }
}

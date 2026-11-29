package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class NominalContractReturnFirstTest {
    @Test
    void interfaceAndTraitRequirementsAcceptExistingReturnFirstMarkers() {
        for (String kind : new String[]{"interface", "trait"}) {
            for (String marker : new String[]{"<-", "•"}) {
                for (String prefix : new String[]{"", "mtd "}) {
                    String source = """
                        define %s Required as
                            %sint %s value(int x);
                        end
                        define class Concrete implements Required as
                            pub value(int x): int { return x * 2; }
                        end
                        """.formatted(kind, prefix, marker);
                    assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(source)), source);
                }
            }
        }
    }

    @Test
    void malformedReturnFirstRequirementsFailClosed() {
        for (String kind : new String[]{"interface", "trait"}) {
            for (String bad : new String[]{
                    "int <- value(): int;", "int • value() -> int;",
                    "int <- • value();", "int • <- value();",
                    "int <- value() { return 42; }", "int • value()",
                    "int < - value();"}) {
                String source = "define " + kind + " Required as " + bad + " end";
                assertThrows(IllegalArgumentException.class, () -> Parser.parse(source), source);
            }
        }
    }

    @Test
    void ordinaryNameFirstAndFieldRequirementsRemainDistinct() {
        assertDoesNotThrow(() -> Parser.parse("""
            define interface Required as
                int field;
                int mtd;
                mtd(): int;
                mtd value(int x): int;
            end
            """));
    }
}

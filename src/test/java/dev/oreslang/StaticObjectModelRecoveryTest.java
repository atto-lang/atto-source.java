package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class StaticObjectModelRecoveryTest {
    @Test
    void removedObjLiteralRejectsWithSpecificDiagnostic() {
        var error = assertThrows(IllegalArgumentException.class, () -> Parser.parse("""
                pub fnc main(): int {
                  const value = obj{foo: 1};
                  return 0;
                }
                """));
        assertTrue(error.getMessage().contains("obj{...} has been removed"), error::getMessage);
    }

    @Test
    void removedDynamicStructRejectsWithSpecificDiagnostic() {
        var error = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                fnc make(): DynamicStruct<int> {
                  return new DynamicStruct<int>();
                }
                pub fnc main(): void { return; }
                """)));
        assertTrue(error.getMessage().contains("DynamicStruct has been removed"), error::getMessage);
    }

    @Test
    void closedInferredStructStillAdmitted() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define module app
                  pub fnc main(): void {
                    const person = infer struct{name: "ore", age: 1};
                    stdio.println(person.name);
                    return;
                  }
                end
                """)));
    }
}

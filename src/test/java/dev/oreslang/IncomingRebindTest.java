package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class IncomingRebindTest {
    private static String program(String body, String argument, String useCaller) {
        return """
                define class Parcel as
                  pub let int n;
                end
                fnc choose(rebind Parcel p, bool yes): Parcel {
                  %s
                  return take! p;
                }
                pub fnc main(): int {
                  let mut Parcel owner = new Parcel(41);
                  val result = choose(%s, true);
                  %s
                  return result.n;
                }
                """.formatted(body, argument, useCaller);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "set p <- new Parcel(42);",
            "if yes do set p <- new Parcel(42); else set p <- new Parcel(43); fi",
            "if yes do if yes do set p <- new Parcel(42); else set p <- new Parcel(44); fi "
                    + "else set p <- new Parcel(43); fi"
    })
    void returningTheReplacementLeavesTheLentOwnerIntact(String body) {
        for (String argument : new String[]{"owner", "borrow! owner"}) {
            TypeChecker.check(Parser.parse(program(body, argument, "if owner.n != 41 do return 0; fi")));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            E_OWNERSHIP | if yes do set p <- new Parcel(42); fi                              | owner       | ''
            E_OWNERSHIP | if yes do set p <- new Parcel(42); else return take! p; fi         | owner       | ''
            E_OWNERSHIP | val first = take! p; set p <- new Parcel(42);                      | owner       | ''
            E_MUTABILITY | set p <- new Parcel(42); set p.n <- 10;                           | owner       | ''
            E_MOVED | set p <- new Parcel(42);                                                | take! owner | if owner.n != 41 do return 0; fi
            """)
    void theOriginalPermissionsStillApply(String code, String body, String argument, String useCaller) {
        String source = program(body, argument, useCaller);
        var failure = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(failure.getMessage().contains(code), failure::getMessage);
    }
}

package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.oreslang.compiler.OresCompiler;
import java.io.ByteArrayOutputStream;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

/** A plain class parameter is a read loan, so `as` cannot make an owner from it. */
final class ReadLoanCastTest {
    private static final String TYPES = """
            define class Animal as
              pub let int legs = 4;
            end
            define class Dog extends Animal as
              pub let int age = 38;
            end
            """;

    @Test
    void aParameterThatTakesOwnershipCanBeDowncast() throws Exception {
        String program = TYPES + """
                fnc read(rebind Animal animal): int {
                  val Dog dog = animal as Dog;
                  return dog.age + dog.legs;
                }
                pub fnc main(): int { return read(new Dog()); }
                """;
        try (Context context = Context.newBuilder("ores").out(new ByteArrayOutputStream())
                .option("engine.WarnInterpreterOnly", "false").build()) {
            assertEquals(42, context.eval(Source.newBuilder("ores", program, "cast.atto").build()).asInt());
        }
    }

    @Test
    void aDowncastCannotTurnTheParameterIntoAnOwner() {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(TYPES + """
                fnc read(Animal animal): int { val Dog dog = animal as Dog; return dog.age; }
                pub fnc main(): int { return 0; }
                """));
        assertTrue(failure.getMessage().contains("E_LIFETIME"), failure::getMessage);
    }
}

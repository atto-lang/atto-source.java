package dev.oreslang.runtime;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CleanupNominalCastCapabilityTest {
    private static final String CLASSES = """
            define class Animal as
            end
            define class Dog extends Animal as
            end
            define class Cat extends Animal as
            end
            """;
    private static final String CHECKED = CLASSES + """
            pub fnc main(): void {
              val Animal animal = new Cat();
              val Dog cast_value = animal as Dog;
              return;
            }
            """;

    @Test
    void trustedRootNominalCastAdmitsButAdversarialRemainsDenied() {
        var parsed = Parser.parse(CHECKED);
        assertDoesNotThrow(() -> CapabilityChecker.check(parsed, IsolatePolicy.developer()));
        var denied = assertThrows(SecurityException.class,
                () -> CapabilityChecker.check(parsed, IsolatePolicy.strictFaas()));
        assertTrue(denied.getMessage().contains("checked nominal cast"), denied::getMessage);
    }

    @Test
    void forbiddenOperandCannotHideBehindCheckedCast() {
        var parsed = Parser.parse(CLASSES + """
                fnc privileged(): Animal {
                  std.process.exit(1);
                  return new Cat();
                }
                pub fnc main(): void {
                  val Dog cast_value = privileged() as Dog;
                  return;
                }
                """);
        var policy = IsolatePolicy.developer().withoutCapabilities(IsolatePolicy.Capability.PROCESS_EXIT);
        var denied = assertThrows(SecurityException.class, () -> CapabilityChecker.check(parsed, policy));
        assertTrue(denied.getMessage().contains("PROCESS_EXIT"), denied::getMessage);
    }

    @Test
    void optionalAndNonNominalCastsRemainFailClosed() {
        var optional = Parser.parse(CHECKED.replace("animal as Dog", "animal as? Dog"));
        assertThrows(SecurityException.class, () -> CapabilityChecker.check(optional, IsolatePolicy.developer()));
        var scalar = Parser.parse("pub fnc main(): int { return 1 as int; }");
        assertThrows(SecurityException.class, () -> CapabilityChecker.check(scalar, IsolatePolicy.developer()));
    }
}

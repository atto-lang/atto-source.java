package dev.oreslang.runtime;

import dev.oreslang.interop.MixedSourceUnit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class LinkedJavaFacadeParsingTest {
    @Test
    void plainModulesDoNotNeedAnotherParseToGenerateJavaFacades() {
        var plain = MixedSourceUnit.parse("plain.atto", "plain.atto",
                "pub fnc answer(): int { return 42; }");
        var units = Map.of(plain.unitId(), plain);
        assertTrue(LinkedProgramRunner.parseJavaFacades(units, false).isEmpty());
        assertTrue(LinkedProgramRunner.parseJavaFacades(units, true).isEmpty());
    }

    @Test
    void onlyUnitsThatContainBothLanguagesGetFacades() {
        var pureJava = MixedSourceUnit.parse("Plain.java", "Plain.java", "public class Plain {}");
        var pureAtto = MixedSourceUnit.parse("plain.atto", "plain.atto",
                "pub fnc answer(): int { return 42; }");
        var attoHost = MixedSourceUnit.parse("bridge.ores", "bridge.ores", """
                pub fnc value(): int { return 42; }
                java {
                    final class Helper {}
                }
                """);
        var javaHost = MixedSourceUnit.parse("Demo.java", "Demo.java", """
                public class Demo {
                    ores {
                        pub fnc value(): int { return 42; }
                    }
                }
                """);
        var units = Map.of(pureJava.unitId(), pureJava, pureAtto.unitId(), pureAtto,
                attoHost.unitId(), attoHost, javaHost.unitId(), javaHost);
        var programs = LinkedProgramRunner.parseJavaFacades(units, false);
        assertEquals(Set.of(attoHost.unitId(), javaHost.unitId()), programs.keySet());
    }

    @Test
    void plainAttoStillRequiresFullCompilation(@TempDir Path dir) throws Exception {
        Path entry = dir.resolve("entry.atto");
        Files.writeString(entry, "pub routine main(): int { return 42; }");
        assertDoesNotThrow(() -> LinkedProgramRunner.validate(entry, Map.of()));
        Files.writeString(entry, "pub routine main(): int { return unknownAnswer(); }");
        var error = assertThrows(IllegalArgumentException.class,
                () -> LinkedProgramRunner.validate(entry, Map.of()));
        assertTrue(error.getMessage().contains("unknownAnswer"), error::getMessage);
    }
}

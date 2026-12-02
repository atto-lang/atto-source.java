package dev.oreslang;
import dev.oreslang.runtime.*;
import java.nio.file.*;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class StrictStandaloneAttoRunnerTest {
    @TempDir Path directory;
    private Path source(String name,String body) throws Exception {
        Path path=directory.resolve(name);
        Files.writeString(path,body);
        return path;
    }
    private LinkedProgramRunner.RunResult run(Path path) throws Exception {
        var policy=IsolatePolicy.developer();
        return LinkedProgramRunner.runStrictStandaloneAtto(path,policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()),PermissionCheckMode.COMPILE,
                ExecutionProfile.parse("jit","server"),Set.of(),Map.of(),null,
                new ByteArrayOutputStream(),new ByteArrayOutputStream());
    }
    @Test void checkAndRunCanonicalBracesAndNestedKeywordScope() throws Exception {
        Path path=source("main.atto","pub fnc main(): int { do if true then if false { return 7; } fi if true { return 42; } return 0; }");
        assertDoesNotThrow(()->LinkedProgramRunner.validate(path,Map.of(),IsolatePolicy.developer(),PermissionCheckMode.COMPILE,true));
        assertEquals(42,run(path).exitStatus());
    }
    @Test void noLegacyFallbackAndNoProfileLeak() throws Exception {
        Path path=source("legacy.atto","pub fnc main(): int { if true { return 42; } fi return 0; }");
        assertThrows(IllegalArgumentException.class,()->run(path));
        assertDoesNotThrow(()->LinkedProgramRunner.validate(path,Map.of(),IsolatePolicy.developer(),PermissionCheckMode.COMPILE,false));
    }
    @Test void nonAttoAndImportsReject() throws Exception {
        assertThrows(IllegalArgumentException.class,()->run(source("main.ores","pub fnc main(): int { return 42; }")));
        assertThrows(IllegalArgumentException.class,()->run(source("import.atto","import { foo } from \"./other.atto\"; pub fnc main(): int { return 42; }")));
    }
}

package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

final class RealtimeSignedLiteralFlowTest {
    @TempDir Path output;

    @Test
    void signedLiteralCallAndReturnReachAuditedPrimitiveBytecode() throws Exception {
        String source = """
                fnc identity(i32 x): i32 { return x; }
                fnc entry(): i32 { return identity(-1); }
                """;
        var artifact = OresCompiler.compileRealtimePrimitiveStrictAtto(source, "entry", 0,
                new RealtimePrimitiveCompiler.Budget(100, 4), output);
        assertEquals(2, artifact.classfileReport().verifiedMethods());
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, null)) {
            var method = loader.loadClass(RealtimePrimitiveCompiler.CLASS_NAME).getDeclaredMethod("entry");
            method.setAccessible(true);
            assertEquals(-1, method.invoke(null));
        }
    }
}

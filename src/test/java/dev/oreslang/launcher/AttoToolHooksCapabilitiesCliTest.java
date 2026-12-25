package dev.oreslang.launcher;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** atto.tool-hooks.v1 manifest: honest about what the Java index emits (I8). */
@ResourceLock(Resources.SYSTEM_OUT)
class AttoToolHooksCapabilitiesCliTest {
    @Test
    void manifestDeclaresPositionFreeIndexAndNoProbes() throws Exception {
        var bytes = new ByteArrayOutputStream();
        PrintStream prior = System.out;
        try (var capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            assertEquals(0, OresMain.exitStatusForArgs(new String[] {"--instrument-capabilities"}));
        } finally {
            System.setOut(prior);
        }
        String m = bytes.toString(StandardCharsets.UTF_8);
        assertTrue(m.contains("\"schema\": \"atto.tool-hooks.capabilities.v1\""), m);
        assertTrue(m.contains("\"contract\": \"atto.tool-hooks.v1\""), m);
        assertTrue(m.contains("\"index\": {\"modes\": [\"aot\"], \"level\": \"L1\"}"), m);
        assertTrue(m.contains("\"coverage\": {\"modes\": [], \"level\": \"L0\"}"), m);
        assertTrue(m.contains("\"stmt\": {\"index\": \"partial\", \"*\": \"unsupported\"}"), m);
        assertTrue(m.contains("\"actor.send\": \"unsupported\""), m);
        assertFalse(m.contains("\"supported\""), "Java emits no fully supported hook yet: " + m);
        assertEquals(2, OresMain.exitStatusForArgs(new String[] {"--instrument-capabilities", "extra"}));
    }
}

package dev.oreslang.compiler;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Shared input with Rust #1703. Static site projection only, not guest parity. */
class ToolingPortableSiteProjectionTest {
    private static final String SOURCE =
        "fnc helper(int x) -> int { return x + 1; } fnc main() -> int { return helper(41); }";
    private static final String UNIT = "case.atto";

    @Test
    void sameInputHasExactUniqueRegionInventory() throws Exception {
        assertEquals("34c2b91f88e2b1d9de58b2e5c709ed1379a8495d595c9426189de665136e12ba",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(SOURCE.getBytes(StandardCharsets.UTF_8))));
        String facts = AttoIndexFactsV1.emit(SOURCE, UNIT, "test");
        assertTrue(facts.contains("\"outcome\":\"accepted\""), facts);
        assertEquals(facts, AttoIndexFactsV1.emit(SOURCE, UNIT, "test"));
        Set<String> expected = Set.of(
            "{\"kind\":\"site\",\"id\":\"helper/1/site/0\",\"fn\":\"helper/1\",\"line\":0,\"col\":0,\"guard\":null}",
            "{\"kind\":\"site\",\"id\":\"main/0/site/0\",\"fn\":\"main/0\",\"line\":0,\"col\":0,\"guard\":null}");
        Set<String> observed = new HashSet<>();
        for (String line : facts.lines().filter(l -> l.startsWith("{\"kind\":\"site\"")).toList()) {
            assertTrue(observed.add(line), "duplicate site " + line);
        }
        assertEquals(expected, observed);
    }

    @Test
    void rejectedSourceCannotPublishARegionPrefix() {
        String bad = SOURCE.replace("helper(41)", "missing_name");
        String facts = AttoIndexFactsV1.emit(bad, UNIT, "test");
        assertTrue(facts.contains("\"outcome\":\"rejected\""), facts);
        assertEquals(1L, facts.lines().count(), facts);
    }
}

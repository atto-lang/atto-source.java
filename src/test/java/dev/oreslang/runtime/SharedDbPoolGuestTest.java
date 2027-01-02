package dev.oreslang.runtime;

import dev.oreslang.stdlib.CoreLibrarySources;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SharedDbPoolGuestTest {
    private static final String CANONICAL_ID = "@atto.alloc/db_pool.atto";
    private static final String LEGACY_ID = "@std/db_pool.ores";
    private static final List<String> CANONICAL_SELECTORS = List.of(
            "atto.alloc/db_pool", "alloc/db_pool");
    private static final List<String> LEGACY_SELECTORS = List.of(
            "std/db_pool", "std/db_pool.atto", "ores.std/db_pool.ores", "atto.std/db_pool");
    // Common-source 879c6b45309a144a115f7e81b001749b5c51248e,
    // tests/fixtures/guests/alloc/db_pool.atto, original fixture bytes.
    private static final String FIXTURE_SHA256 = "ebbbe920d60b2a5e47af43d1c37ff3c564040fd03f4458f7427fd9397b140859";
    @TempDir Path temp;

    @Test
    void oneCanonicalSourceBacksBothRegistriesWithoutChangingUnitIds() throws Exception {
        String canonical = Files.readString(Path.of("library/alloc/db_pool.atto"));
        assertFalse(Files.exists(Path.of("stdlib/db_pool.atto")));
        assertTrue(CoreLibrarySources.sharedUnitNames().contains("alloc/db_pool"));
        for (String selector : CANONICAL_SELECTORS) {
            var unit = CoreLibrarySources.libraryUnit(selector);
            assertEquals(CANONICAL_ID, unit.unitId());
            assertEquals(CoreLibrarySources.Layer.ALLOC, unit.layer());
            assertEquals(canonical, CoreLibrarySources.librarySource(unit));
        }
        for (String selector : LEGACY_SELECTORS) {
            assertEquals(LEGACY_ID, CoreLibrarySources.unitId(selector));
            assertEquals(canonical, CoreLibrarySources.source(selector));
        }
    }

    @Test
    void canonicalGuestExercisesAllPoolOperationsThroughBothRegistries() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("src/test/resources/stdlib-parity/shared/alloc/db_pool.atto"));
        assertEquals(FIXTURE_SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        String fixture = new String(bytes, StandardCharsets.UTF_8);
        String original = "pub fnc main(): int {";
        assertTrue(fixture.indexOf(original) >= 0);
        assertEquals(fixture.indexOf(original), fixture.lastIndexOf(original));
        String adapted = fixture.replace(original, "pub fnc canonical_result(): int {");
        for (String selector : CANONICAL_SELECTORS) {
            runGuest(selector, CANONICAL_ID, adapted);
        }
        for (String selector : LEGACY_SELECTORS) {
            runGuest(selector, LEGACY_ID, adapted);
        }
    }

    private void runGuest(String selector, String unitId, String fixture) throws Exception {
        Path entry = temp.resolve(selector.replace('/', '_') + ".atto");
        Files.writeString(entry, "import module db_pool from \"" + selector + "\";\n"
                + fixture + "\npub routine main(): void { stdio.println(canonical_result()); return; }\n");
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var linked = LinkedProgramRunner.run(entry, IsolatePolicy.developer(), ExecutionProfile.serverJit(), out, err);
        assertTrue(linked.units().containsKey(unitId), "missing linked unit " + unitId);
        assertEquals("42", out.toString(StandardCharsets.UTF_8).trim(),
                () -> selector + ": " + err.toString(StandardCharsets.UTF_8));
        System.out.println("SHARED_DB_POOL_GUEST_PASS " + selector + " " + unitId);
    }
}

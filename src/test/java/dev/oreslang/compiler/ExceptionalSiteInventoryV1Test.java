package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.compiler.ExceptionalSiteInventoryV1.Profile.*;
import static dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Kind.*;

final class ExceptionalSiteInventoryV1Test {
    @Test
    void strictSourceCannotPublishLegacyExceptionalEvidence() {
        var failure = assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.analyze(
                "fnc f(): int { throw! new Error(\"strict\"); }", STRICT));
        assertTrue(failure.getMessage().contains("ATTO_STRICT_TYPED_TRAP_UNSUPPORTED"), failure::getMessage);
        var result = ExceptionalSiteInventoryV1.analyze("fnc main(): int { return 42; }", STRICT);
        assertFalse(result.complete());
        assertFalse(result.proofAvailable());
        assertTrue(result.functions().stream().allMatch(f -> f.projection().origins().isEmpty()));
    }

    @Test
    void nestedCompatibilityCatchIsNeverItsOwnCandidate() {
        var result = ExceptionalSiteInventoryV1.analyze("""
                fnc probe(): void {
                    try {
                        try { throw! new Error("inner"); }
                        catch (err) { throw! new Error("outer"); }
                    } catch (outer) { return; }
                }
                """, COMPATIBILITY);
        var function = result.functions().stream().filter(f -> f.name().equals("probe")).findFirst().orElseThrow();
        var origins = function.projection().origins();
        assertEquals(2, origins.size());
        assertEquals(THROW, origins.get(0).channel());
        assertEquals(THROW, origins.get(1).channel());
        assertEquals(2, origins.get(0).lexicalCatchCandidates().size());
        assertEquals(List.of(origins.get(0).lexicalCatchCandidates().getLast()),
                origins.get(1).lexicalCatchCandidates());
        assertFalse(result.complete());
        assertFalse(result.proofAvailable());
    }

    @Test
    void invalidOperandsAndMalformedSourceNeverEmitAReport() {
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.analyze(
                "fnc f(): void { throw! 1; }", COMPATIBILITY));
        var missing = assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.analyze(
                "fnc f(): void { throw! new Error(); }", COMPATIBILITY));
        assertTrue(missing.getMessage().contains("missing field 'message'"), missing::getMessage);
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.analyze(
                "fnc f(", COMPATIBILITY));
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.analyze(
                "x".repeat(262145), STRICT));
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.analyze(
                "fnc f(): void {} // " + (char) 0xd800, STRICT));
    }

    @Test
    void digestBindsExactSourceEvenWhenProjectionIsUnchanged() {
        var a = ExceptionalSiteInventoryV1.analyze("fnc f(): int { return 42; }", STRICT);
        var b = ExceptionalSiteInventoryV1.analyze("fnc f(): int { return 42; }\n", STRICT);
        assertNotEquals(a.sourceSha256(), b.sourceSha256());
        assertEquals(a.functions(), b.functions());
        assertFalse(a.proofAvailable());
    }

    @Test
    void checkedSidecarPreservesProfileSourceAndUnresolvedCallSite() {
        String source = "fnc answer(): int { return 42; }\nfnc main(): int { return answer(); }\n";
        String wire = ExceptionalSiteInventoryV1.emitSidecar(source, "src/main.atto", STRICT);
        assertTrue(wire.startsWith("atto-error-sites-v1\tsrc/main.atto\t"
                + ExceptionalSiteSidecarV1.digest(source) + "\tSTRICT\tPARTIAL\n"));
        assertTrue(wire.contains("\tCALL_GAP\n"), wire);
        assertEquals(wire, ExceptionalSiteInventoryV1.emitSidecar(source, "src/main.atto", STRICT));
        assertNotEquals(wire, ExceptionalSiteInventoryV1.emitSidecar(source + "\n", "src/main.atto", STRICT));
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.emitSidecar(
                "fnc f(): int { throw! new Error(\"strict\"); }", "src/f.atto", STRICT));
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.emitSidecar(
                source, "../main.atto", STRICT));
    }


    @Test
    void directTargetsComeFromCheckedProgramIdentityButRemainPartial() {
        var report = ExceptionalSiteInventoryV1.analyze("""
                fnc answer(): int { return 42; }
                fnc caller(): int { return answer(); }
                fnc nested(): int { return answer() + 1; }
                """, STRICT);
        var answer = report.functions().stream().filter(f -> f.name().equals("answer")).findFirst().orElseThrow();
        var caller = report.functions().stream().filter(f -> f.name().equals("caller")).findFirst().orElseThrow();
        assertEquals(1, report.checkedTargets().size());
        var edge = report.checkedTargets().getFirst();
        assertEquals(new ExceptionalSiteInventoryV1.DeclarationSite(caller.moduleOrdinal(), caller.declarationOrdinal()), edge.caller());
        assertEquals(new ExceptionalSiteInventoryV1.DeclarationSite(answer.moduleOrdinal(), answer.declarationOrdinal()), edge.target());
        assertEquals(CALL_GAP, caller.nodes().get(edge.node()).kind());
        assertEquals(ExceptionalSiteInventoryV1.CallBoundary.DIRECT, edge.boundary());
        assertFalse(report.complete());
        assertFalse(report.proofAvailable());
    }

    @Test
    void checkedTargetBundleBindsBothStreamsAndRetainsPartialCoverage() {
        String source = "fnc answer(): int { return 42; }\nfnc caller(): int { return answer(); }\n";
        var bundle = ExceptionalSiteInventoryV1.emitCallBundle(source, "src/main.atto", STRICT);
        assertEquals(ExceptionalSiteInventoryV1.emitSidecar(source, "src/main.atto", STRICT), bundle.sites());
        assertTrue(bundle.calls().startsWith("atto-error-calls-v1\t"
                + ExceptionalSiteSidecarV1.digest(bundle.sites()) + "\tPARTIAL\n"));
        assertEquals(1L, bundle.calls().lines().filter(l -> l.startsWith("C\t")).count());
        assertTrue(bundle.calls().contains("\tDIRECT\n"));
        assertNotEquals(bundle.calls(), ExceptionalSiteInventoryV1.emitCallBundle(
                source + "\n", "src/main.atto", STRICT).calls());
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.emitCallBundle(
                "fnc f(): int { throw! new Error(\"strict\"); }", "src/f.atto", STRICT));
    }

}

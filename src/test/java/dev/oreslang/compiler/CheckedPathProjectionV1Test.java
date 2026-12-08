package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.compiler.ExceptionalSiteInventoryV1.Profile.*;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Boundary.*;

final class CheckedPathProjectionV1Test {
    @Test
    void literalReturnBindsTheExactParentFromTheCheckedSource() {
        String source = "fnc main(): int { return 42; }";
        var b = ExceptionalSiteInventoryV1.emitPathBundle(source, "src/main.atto", STRICT, 0, 0, CLOSED);
        assertEquals(ExceptionalSiteInventoryV1.emitCallBundle(source, "src/main.atto", STRICT), b.parent());
        String prefix = "atto-path-outcomes-v1\t" + ExceptionalSiteSidecarV1.digest(b.parent().calls());
        assertEquals(prefix + "\t0\t0\tCLOSED\tPARTIAL\nN\t0\tRETURN\nZ\t1\t0\n", b.path());
        assertNotEquals(b.path(), ExceptionalSiteInventoryV1.emitPathBundle(
                source + "\n", "src/main.atto", STRICT, 0, 0, CLOSED).path());
    }

    @Test
    void strictRejectionIsNotBypassedAndCompatibilityThrowRetainsGap() {
        String source = "fnc f(): void { throw! new Error(\"failure\"); }";
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.emitPathBundle(
                source, "src/f.atto", STRICT, 0, 0, CLOSED));
        var b = ExceptionalSiteInventoryV1.emitPathBundle(source, "src/f.atto", COMPATIBILITY, 0, 0, CLOSED);
        assertTrue(b.path().contains("\tTHROW\t"), b::path);
        assertTrue(b.path().contains("\tPROPAGATE\n"), b::path);
        assertTrue(b.path().contains("\tGAP\n"), b::path);
        assertFalse(b.path().contains("\tRETURN\n"), b::path);
    }

    @Test
    void unsupportedCallIsGapNotSuccessAndInvalidRootRejects() {
        String source = "fnc f(): int { return 42; }\nfnc main(): int { return f(); }";
        var b = ExceptionalSiteInventoryV1.emitPathBundle(source, "src/main.atto", STRICT, 0, 1, CLOSED);
        assertTrue(b.path().endsWith("N\t0\tGAP\nZ\t1\t0\n"), b::path);
        assertThrows(IllegalArgumentException.class, () -> ExceptionalSiteInventoryV1.emitPathBundle(
                source, "src/main.atto", STRICT, 0, 99, CLOSED));
    }

    @Test
    void encoderRejectsMalformedEdgesAndTerminalTransitions() {
        var k = ExceptionalPathSidecarV1.Kind.STEP;
        var ret = ExceptionalPathSidecarV1.Kind.RETURN;
        var terminal = new ExceptionalPathSidecarV1.Node(ret, java.util.List.of());
        for (var targets : java.util.List.of(java.util.List.<Integer>of(), java.util.List.of(2),
                java.util.List.of(1,1), java.util.List.of(1,0), java.util.List.of(-1))) {
            assertThrows(IllegalArgumentException.class, () -> ExceptionalPathSidecarV1.encode(
                    "parent",0,0,CLOSED,java.util.List.of(new ExceptionalPathSidecarV1.Node(k,targets),terminal)));
        }
        assertThrows(IllegalArgumentException.class, () -> ExceptionalPathSidecarV1.encode("parent",0,0,CLOSED,
                java.util.List.of(new ExceptionalPathSidecarV1.Node(ret,java.util.List.of(0)))));
    }
}

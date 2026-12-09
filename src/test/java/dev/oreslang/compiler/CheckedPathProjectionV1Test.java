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

    // The checked frontend supplies real source bodies. Graph assertions
    // distinguish normal entry from a path that has seen one or more throws.
    private static java.util.Set<String> outcomes(String wire) {
        var rows = wire.lines().filter(l -> l.startsWith("N\t"))
                .map(l -> l.split("\t")).toList();
        var outcomes = new java.util.HashSet<String>();
        walk(rows,0,0,outcomes,new java.util.HashSet<>());
        return outcomes;
    }

    private static void walk(java.util.List<String[]> rows,int id,int failures,
            java.util.Set<String> outcomes,java.util.Set<Integer> active) {
        assertTrue(active.add(id),"unexpected cycle in structured subset");
        var row=rows.get(id);
        assertEquals(id,Integer.parseInt(row[1]));
        if (row[2].equals("THROW") || row[2].equals("RAISE") || row[2].equals("ERR")) failures++;
        if (row.length==3) outcomes.add(row[2]+":"+failures);
        else for(int i=3;i<row.length;i++) walk(rows,Integer.parseInt(row[i]),failures,outcomes,active);
        active.remove(id);
    }

    private static String compatibilityPath(String source) {
        return ExceptionalSiteInventoryV1.emitPathBundle(source,"src/f.atto",COMPATIBILITY,0,0,CLOSED).path();
    }

    @Test
    void lexicalCatchReturnPreservesFailureHistoryAndDeclineAlternative() {
        var result=outcomes(compatibilityPath("""
                fnc f(): void {
                    try { throw! new Error("inner"); } catch (err) { return; }
                }
                """));
        assertTrue(result.contains("RETURN:1"),result::toString);
        assertTrue(result.contains("PROPAGATE:1"),result::toString);
        assertFalse(result.contains("RETURN:0"),result::toString);
        assertTrue(result.stream().anyMatch(x->x.startsWith("GAP:")));
    }

    @Test
    void handlerFailureRoutesOutwardAndNeverReentersItself() {
        var result=outcomes(compatibilityPath("""
                fnc f(): void {
                    try {
                        try { throw! new Error("inner"); }
                        catch (err) { throw! new Error("handler"); }
                    } catch (outer) { return; }
                }
                """));
        assertTrue(result.contains("RETURN:1"),result::toString);
        assertTrue(result.contains("RETURN:2"),result::toString);
        assertTrue(result.contains("PROPAGATE:2"),result::toString);
        assertFalse(result.contains("RETURN:0"),result::toString);
        assertFalse(result.stream().anyMatch(x->x.endsWith(":3")),result::toString);
    }

    @Test
    void nonOrdinaryFailuresBypassCatchAndFinallyStaysUnknown() {
        for (String channel : java.util.List.of("raise","panic")) {
            String source="fnc f(): void { try { "+channel+"! new Error(\"failure\"); } catch (err) { return; } }";
            var result=outcomes(compatibilityPath(source));
            assertFalse(result.stream().anyMatch(x->x.startsWith("RETURN:")),result::toString);
            assertTrue(result.contains(channel.equals("raise")?"PROPAGATE:1":"PANIC:0"),result::toString);
        }
        var result=outcomes(compatibilityPath("""
                fnc f(): void {
                    try { throw! new Error("failure"); }
                    catch (err) { return; }
                    finally { panic! new Error("cleanup"); }
                }
                """));
        assertEquals(java.util.Set.of("GAP:0"),result);
    }
    @Test
    void checkedObligationBundleRetainsAllPathsWithoutInventingDischarge() {
        String source = "fnc f(): void { try { throw! new Error(\"failure\"); } catch (err) { return; } }";
        var b=ExceptionalSiteInventoryV1.emitObligationBundle(source,"src/f.atto",COMPATIBILITY,0,0,CLOSED);
        var original=ExceptionalSiteInventoryV1.emitPathBundle(source,"src/f.atto",COMPATIBILITY,0,0,CLOSED);
        assertEquals(original.parent(),b.parent());
        assertEquals(original.path(),b.path());
        assertTrue(b.obligations().startsWith("atto-path-obligations-v1\t"
                +ExceptionalSiteSidecarV1.digest(b.path())+"\tPARTIAL\n"));
        assertTrue(b.obligations().contains("\tISSUE\t0\n"));
        assertTrue(b.obligations().contains("\tTRANSFER\t0\n"));
        assertTrue(b.obligations().contains("\tRETURN\n"));
        assertFalse(b.obligations().contains("\tDISCHARGE"));
        assertFalse(b.obligations().contains("\tCLAIM"));
    }

    @Test
    void cleanSourceAndUnmodeledCallAreDistinct() {
        var clean=ExceptionalSiteInventoryV1.emitObligationBundle("fnc main(): int { return 42; }",
                "src/main.atto",STRICT,0,0,CLOSED);
        assertTrue(clean.obligations().endsWith("N\t0\tRETURN\nZ\t0\t1\n"));
        var gap=ExceptionalSiteInventoryV1.emitObligationBundle(
                "fnc f(): int { return 42; }\nfnc main(): int { return f(); }",
                "src/main.atto",STRICT,0,1,CLOSED);
        assertTrue(gap.obligations().endsWith("N\t0\tGAP\nZ\t0\t1\n"));
    }

    @Test
    void ambiguousTransferAndMissingHintReject() {
        var k=ExceptionalPathSidecarV1.Kind.class;
        var nodes=java.util.List.of(
                new ExceptionalPathSidecarV1.Node(Enum.valueOf(k,"STEP"),java.util.List.of(1,2)),
                new ExceptionalPathSidecarV1.Node(Enum.valueOf(k,"THROW"),java.util.List.of(3)),
                new ExceptionalPathSidecarV1.Node(Enum.valueOf(k,"THROW"),java.util.List.of(3)),
                new ExceptionalPathSidecarV1.Node(Enum.valueOf(k,"PROPAGATE"),java.util.List.of()));
        String d="a".repeat(64);
        assertThrows(IllegalArgumentException.class,()->ExceptionalObligationSidecarV1.encode(
                "parent",0,0,CLOSED,d,nodes,java.util.Map.of(1,"Error",2,"Error")));
        assertThrows(IllegalArgumentException.class,()->ExceptionalObligationSidecarV1.encode(
                "parent",0,0,CLOSED,d,nodes,java.util.Map.of(1,"Error")));
    }

}

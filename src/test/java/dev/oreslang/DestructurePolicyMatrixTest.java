package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Bounded syntax-policy differential, not executable capture admission. */
final class DestructurePolicyMatrixTest {
    private record Expected(Ast.BindingKind kind, boolean mutable) {}
    private static final String[] OUTERS = {"const", "const mut", "let", "let mut", "val", "val mut"};
    private static final String[] LEAVES = {"", "mut", "const", "const mut", "let", "let mut", "val", "val mut"};

    // Independent spelling table; do not call parser policy helpers here.
    private static Expected explicit(String spelling) {
        return switch (spelling) {
            case "const" -> new Expected(Ast.BindingKind.CONST, false);
            case "const mut" -> new Expected(Ast.BindingKind.CONST, true);
            case "let" -> new Expected(Ast.BindingKind.LET, false);
            case "let mut" -> new Expected(Ast.BindingKind.LET, true);
            case "val", "val mut" -> new Expected(Ast.BindingKind.VAL, true);
            default -> throw new AssertionError(spelling);
        };
    }
    private static Expected expected(String outer, String leaf) {
        Expected inherited = explicit(outer);
        if (leaf.isEmpty()) return inherited;
        if (leaf.equals("mut"))
            return inherited.mutable() ? null : new Expected(inherited.kind(), true);
        return explicit(leaf);
    }
    private static String binding(String spelling, String name) {
        return spelling.isEmpty() ? name : spelling + " " + name;
    }
    private static void check(Expected expected, Ast.LocalBindingPolicy actual, String context) {
        assertNotNull(actual, context);
        assertEquals(expected.kind(), actual.kind(), context);
        assertEquals(expected.mutable(), actual.mutableReferent(), context);
    }
    @Test void exhaustiveSiblingAndCapturePolicies() {
        int admitted = 0, rejected = 0;
        for (String outer : OUTERS) for (String left : LEAVES) for (String right : LEAVES) {
            String header = outer + " [" + binding(left, "a") + "," + binding(right, "b") + "] as result";
            Expected a = expected(outer, left), b = expected(outer, right);
            if (a == null || b == null) {
                var failure = assertThrows(IllegalArgumentException.class,
                        () -> Parser.parseStrictLocalCaptureHeader(header), header);
                assertTrue(failure.getMessage().contains("E_DESTRUCTURE_POLICY"), header);
                rejected++;
                continue;
            }
            var root = Parser.parseStrictLocalCaptureHeader(header);
            assertEquals(Ast.LocalPatternKind.ARRAY, root.kind(), header);
            assertEquals(2, root.items().size(), header);
            check(a, ((Ast.LocalPatternLeaf) root.items().get(0)).policy(), header);
            check(b, ((Ast.LocalPatternLeaf) root.items().get(1)).policy(), header);
            check(explicit(outer), root.capture().policy(), header);
            admitted++;
        }
        assertEquals(324, admitted);
        assertEquals(60, rejected);
    }
    @Test void nestedOverrideDoesNotEscapeToSiblingOrOuterCapture() {
        int cases = 0;
        for (String outer : OUTERS) for (String nested : OUTERS) {
            String header = outer + " (" + nested + " [a,b] as inner,c) as result";
            var root = Parser.parseStrictLocalCaptureHeader(header);
            var group = (Ast.LocalPatternGroup) root.items().get(0);
            check(explicit(nested), ((Ast.LocalPatternLeaf) group.items().get(0)).policy(), header);
            check(explicit(nested), ((Ast.LocalPatternLeaf) group.items().get(1)).policy(), header);
            check(explicit(nested), group.capture().policy(), header);
            check(explicit(outer), ((Ast.LocalPatternLeaf) root.items().get(1)).policy(), header);
            check(explicit(outer), root.capture().policy(), header);
            cases++;
        }
        assertEquals(36, cases);
    }
    @Test void captureMatrixDoesNotGrantExecutableAdmission() {
        for (String outer : OUTERS) {
            String source = "pub fnc main(): void { " + outer + " [a,b] as result = foo(); return; }";
            var failure = assertThrows(IllegalArgumentException.class, () -> Parser.parseStrictAtto(source), source);
            assertTrue(failure.getMessage().contains("E_DESTRUCTURE_CAPTURE_UNSUPPORTED"), source);
        }
    }
}

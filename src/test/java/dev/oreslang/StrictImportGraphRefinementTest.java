package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Actual strict front-end refinement; not runtime execution or AOT. */
final class StrictImportGraphRefinementTest {
    private static final String A = "src/a.atto";
    private static final String B = "src/b.atto";
    private static final String C = "src/c.atto";
    private static final String D = "src/d.atto";

    @Test
    void sameDependencySetDifferentBindingsRequiresRecheckingAndAtomicRollback() {
        var files = Map.of(
                A, "pub fnc left(): bool { return true; } pub fnc right(): String { return \"a\"; }",
                B, "pub fnc left(): String { return \"b\"; } pub fnc right(): bool { return false; }",
                C, """
                   import fnc {left} from "pkg.left";
                   import fnc {right} from "pkg.right";
                   pub fnc both(): bool { return left(); }
                   """,
                D, """
                   import fnc {both} from "./c.atto";
                   pub fnc downstream(): bool { return both(); }
                   """);
        var normal = Map.of(C, Map.of("pkg.left", A, "pkg.right", B));
        var swapped = Map.of(C, Map.of("pkg.left", B, "pkg.right", A));
        var compiler = new IncrementalCompiler();
        var first = compiler.compileStrictAtto(files, normal);
        assertEquals(Set.of(A, B), first.units().get(C).dependencies());
        assertEquals(Set.of(A,B,C,D), first.rebuiltUnits());
        var error = assertThrows(SourceUnitDiagnosticException.class,
                () -> compiler.compileStrictAtto(files, swapped));
        assertEquals(C, error.unitId());
        assertTrue(error.detail().contains("return value has type STRING but expected BOOL"),
                error::getMessage);
        var restored = compiler.compileStrictAtto(files, normal);
        assertEquals(Set.of(A,B,C,D), restored.reusedUnits());
        assertTrue(restored.rebuiltUnits().isEmpty());
        assertEquals(first.units(), restored.units());
    }

    @Test
    void successfulBindingSwapInvalidatesReverseDependentsEvenWithSameAbiAndDependencySet() {
        var files = Map.of(
                A, "pub fnc left(): bool { return true; } pub fnc right(): bool { return true; }",
                B, "pub fnc left(): bool { return false; } pub fnc right(): bool { return false; }",
                C, """
                   import fnc {left} from "pkg.left";
                   import fnc {right} from "pkg.right";
                   pub fnc both(): bool { return left(); }
                   """,
                D, """
                   import fnc {both} from "./c.atto";
                   pub fnc downstream(): bool { return both(); }
                   """);
        var normal = Map.of(C, Map.of("pkg.left", A, "pkg.right", B));
        var swapped = Map.of(C, Map.of("pkg.left", B, "pkg.right", A));
        var compiler = new IncrementalCompiler();
        var first = compiler.compileStrictAtto(files, normal);
        var second = compiler.compileStrictAtto(files, swapped);
        assertEquals(first.units().get(C).dependencies(), second.units().get(C).dependencies());
        assertEquals(Set.of(C,D), second.rebuiltUnits());
        assertEquals(Set.of(A,B), second.reusedUnits());
        assertEquals(Set.of(A,B,C,D), compiler.compileStrictAtto(files, swapped).reusedUnits());
    }

    @Test
    void cyclicGraphRejectsInvalidAbiTransactionAndKeepsBodyOnlyEditLocal() {
        var files = new LinkedHashMap<String,String>();
        files.put(A, "import fnc {b} from \"./b.atto\"; pub fnc a(): bool { return b(); }");
        files.put(B, "import fnc {a} from \"./a.atto\"; pub fnc b(): bool { return true; }");
        files.put(C, "import fnc {a} from \"./a.atto\"; pub fnc c(): bool { return a(); }");
        files.put(D, "pub fnc unrelated(): bool { return true; }");
        var compiler = new IncrementalCompiler();
        var first = compiler.compileStrictAtto(files);
        assertEquals(Set.of(A,B,C,D), first.rebuiltUnits());
        assertTrue(first.initializationGroups().stream().anyMatch(g -> Set.copyOf(g).equals(Set.of(A,B))));
        var edited = new LinkedHashMap<>(files);
        edited.put(B, "import fnc {a} from \"./a.atto\"; pub fnc b(): String { return \"wrong\"; }");
        var error = assertThrows(SourceUnitDiagnosticException.class,
                () -> compiler.compileStrictAtto(edited));
        assertEquals(A, error.unitId());
        assertTrue(error.detail().contains("return value has type STRING but expected BOOL"), error::getMessage);
        var restored = compiler.compileStrictAtto(files);
        assertEquals(first.units(), restored.units());
        assertEquals(Set.of(A,B,C,D), restored.reusedUnits());
        edited.put(B, "import fnc {a} from \"./a.atto\"; pub fnc b(): bool { return false; }");
        var changed = compiler.compileStrictAtto(edited);
        assertEquals(Set.of(B), changed.rebuiltUnits());
        assertEquals(Set.of(A,C,D), changed.reusedUnits());
        assertEquals(first.initializationGroups(), changed.initializationGroups());
    }
}

package dev.oreslang;

import dev.oreslang.compiler.IncrementalCompiler;
import dev.oreslang.compiler.SourceUnitDiagnosticException;
import dev.oreslang.ast.AnnotationExpander;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import java.util.LinkedHashMap;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class IncrementalAdmissionPhaseRollbackTest {
    private static final String FIRST = "a.atto", LAST = "z.atto";
    private static final String OLD = "pub fnc answer(): int { return 7; }";
    private static final String NEW = "pub fnc answer(): int { return 8; }";
    private static final String TAIL = "pub fnc tail(): int { return 9; }";

    private static LinkedHashMap<String,String> snapshot(String first, String last) {
        var files = new LinkedHashMap<String,String>();
        files.put(FIRST, first);
        files.put(LAST, last);
        return files;
    }

    private static void unchanged(IncrementalCompiler.BuildResult old,
                                  IncrementalCompiler.BuildResult now) {
        assertEquals(old.units().keySet(), now.units().keySet());
        assertEquals(old.units().keySet(), now.reusedUnits());
        assertTrue(now.rebuiltUnits().isEmpty());
        assertTrue(now.reparsedUnits().isEmpty());
        assertEquals(old.initializationGroups(), now.initializationGroups());
        assertEquals(old.namespaceInterfaces(), now.namespaceInterfaces());
        assertEquals(old.packageInterfaces(), now.packageInterfaces());
        old.units().forEach((id, unit) -> assertSame(unit, now.units().get(id), id));
    }

    private static boolean originatesIn(Throwable error, Class<?> owner) {
        for (Throwable cause = error; cause != null; cause = cause.getCause())
            for (StackTraceElement frame : cause.getStackTrace())
                if (frame.getClassName().equals(owner.getName())) return true;
        return false;
    }

    private static void rollback(String bad, Class<?> phase, String diagnostic) {
        var c = new IncrementalCompiler();
        var original = snapshot(OLD, TAIL);
        var legacy = c.compile(original);
        var strict = c.compileStrictAtto(original);
        var failed = snapshot(NEW, bad);
        var error = assertThrows(SourceUnitDiagnosticException.class, () -> c.compile(failed));
        assertEquals(LAST, error.unitId());
        assertTrue(error.detail().contains(diagnostic), error::getMessage);
        assertTrue(originatesIn(error, phase), "failure must reach " + phase.getName());
        unchanged(legacy, c.compile(original));
        unchanged(strict, c.compileStrictAtto(original));
        var committed = c.compile(snapshot(NEW, TAIL));
        assertEquals(Set.of(FIRST), committed.reparsedUnits());
        assertEquals(Set.of(FIRST), committed.rebuiltUnits());
        assertEquals(Set.of(LAST), committed.reusedUnits());
        assertNotSame(legacy.units().get(FIRST), committed.units().get(FIRST));
        assertSame(legacy.units().get(LAST), committed.units().get(LAST));
        unchanged(strict, c.compileStrictAtto(original));
        assertEquals(OLD, legacy.units().get(FIRST).sourceText());
    }

    @Test
    void annotationExpansionCollisionDoesNotPublishStagedSyntax() {
        String bad = """
                define class Bad as
                  @FromJson("first")
                  foo_bar: String;
                  @FromJson("second")
                  fooBar: String;
                end
                """;
        var ast = assertDoesNotThrow(() -> Parser.parse(bad));
        var error = assertThrows(IllegalArgumentException.class, () -> AnnotationExpander.expand(ast));
        assertTrue(error.getMessage().contains("collides"), error::getMessage);
        rollback(bad, AnnotationExpander.class, "collides");
    }

    @Test
    void lateOwnershipRejectionDoesNotPublishEarlierCheckedUnit() {
        String bad = """
                fnc gen* leaked(Option<borrow int> wrapped): Iterator<int> {
                  yield 1;
                  return;
                }
                """;
        var ast = assertDoesNotThrow(() -> Parser.parse(bad));
        var error = assertThrows(IllegalArgumentException.class, () -> OwnershipChecker.check(ast));
        assertTrue(error.getMessage().contains("cannot yield while a borrow is live"), error::getMessage);
        rollback(bad, OwnershipChecker.class, "cannot yield while a borrow is live");
    }
}

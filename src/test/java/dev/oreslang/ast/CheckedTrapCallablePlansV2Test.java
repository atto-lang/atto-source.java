package dev.oreslang.ast;

import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import java.util.IdentityHashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.ast.CheckedTrapPlansV2.Shape.*;

final class CheckedTrapCallablePlansV2Test {
    private static Ast.FunctionDecl function(Ast.Program program, String name) {
        return program.modules().stream().flatMap(m -> m.declarations().stream())
                .filter(Ast.FunctionDecl.class::isInstance).map(Ast.FunctionDecl.class::cast)
                .filter(fn -> fn.name().equals(name)).findFirst().orElseThrow();
    }

    @Test void checkedDeclarationHasStaticShapeInActualCompilerProgram() {
        String source = """
                trap fnc optional(): Option<int> { return None; }
                trap fnc existing(): Result<Option<int>, Error> {
                  val Option<int> missing = None;
                  return Ok(missing);
                }
                trap fnc scalar(): int { return 42; }
                fnc raw(): int { return 42; }
                """;
        Ast.Program first = OresCompiler.parseAndTypeCheck(source);
        Ast.Program second = OresCompiler.parseAndTypeCheck(source);
        Map<Object, CheckedTrapPlansV2.Shape> plans = CheckedTrapPlansV2.forProgram(first);
        assertEquals(NORMALIZE_OPTION, plans.get(function(first, "optional")));
        assertEquals(PRESERVE_RESULT, plans.get(function(first, "existing")));
        assertEquals(WRAP_VALUE, plans.get(function(first, "scalar")));
        assertNull(plans.get(function(first, "raw")));
        assertNull(plans.get(function(second, "optional")));
        assertThrows(UnsupportedOperationException.class,
                () -> plans.put(function(first, "optional"), WRAP_VALUE));
        Map<Object, CheckedTrapPlansV2.Shape> conflict = new IdentityHashMap<>(plans);
        conflict.put(function(first, "optional"), WRAP_VALUE);
        assertThrows(IllegalStateException.class, () -> CheckedTrapPlansV2.publish(first, conflict));
        assertEquals(NORMALIZE_OPTION, plans.get(function(first, "optional")));
    }

    @Test void unrelatedOrUntrappedNodeCannotBePlanOwner() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("fnc raw(): int { return 42; }");
        Ast.Program empty = new Ast.Program(java.util.List.of());
        assertThrows(IllegalArgumentException.class,
                () -> CheckedTrapPlansV2.publish(empty, Map.of(function(checked, "raw"), WRAP_VALUE)));
        assertThrows(IllegalArgumentException.class,
                () -> CheckedTrapPlansV2.publish(empty, Map.of(new Ast.NameExpr("raw"), WRAP_VALUE)));
        assertTrue(CheckedTrapPlansV2.forProgram(empty).isEmpty());
    }
}

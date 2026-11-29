package dev.oreslang.compiler;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class AttoIndexFactsV0Test {
    @Test void emitsDeterministicCheckedLineageAndCalls() throws Exception {
        String source="fnc identity(int input) -> int { return input; }\nfnc main() -> int { const int raw = 42; const int renamed = identity(raw); return renamed; }";
        String a=AttoIndexFactsV0.emit(source,"main.atto");
        assertEquals(a,AttoIndexFactsV0.emit(source,"main.atto"));
        assertTrue(a.contains("\"kind\":\"CALLS\""));
        assertTrue(a.contains("\"kind\":\"DERIVED_FROM\""));
        assertTrue(a.contains("\"name\":\"renamed\""));
        assertNotEquals(a,AttoIndexFactsV0.emit(source.replace("42","43"),"main.atto"));
    }
    @Test void rejectsUnsupportedControlFlowAndInvalidTypes() {
        assertThrows(IllegalArgumentException.class,()->AttoIndexFactsV0.emit("fnc main() -> int { if true { return 1; } return 2; }","main.atto"));
        assertThrows(IllegalArgumentException.class,()->AttoIndexFactsV0.emit("fnc main() -> int { return missing; }","main.atto"));
    }
}

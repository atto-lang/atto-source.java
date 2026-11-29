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
    @Test void emitsCanonicalPartialJsonlWithoutInventingPositions() throws Exception {
        String source="fnc identity(int input) -> int { return input; }\nfnc main() -> int { return identity(42); }";
        String result=AttoIndexFactsV0.emitV1(source,"main.atto");
        var records=result.lines().toList();
        assertTrue(records.getFirst().contains("\"schema\":\"atto-index-facts-v1\""));
        assertTrue(records.getFirst().contains("\"precision\":\"unknown\""));
        assertTrue(records.stream().anyMatch(n->n.contains("\"kind\":\"function\"")&&n.contains("\"id\":\"identity/1\"")&&n.contains("\"coverage\":\"partial\"")));
        assertTrue(records.stream().anyMatch(n->n.contains("\"kind\":\"call\"")&&n.contains("\"callee\":\"identity/1\"")&&n.contains("\"certainty\":\"MAY\"")));
        assertTrue(records.stream().skip(1).allMatch(n->n.contains("\"line\":0")));
        for(String line:records){
            try(var parser=new com.fasterxml.jackson.core.JsonFactory().createParser(line)){
                assertEquals(com.fasterxml.jackson.core.JsonToken.START_OBJECT,parser.nextToken());
                parser.skipChildren();assertNull(parser.nextToken());
            }
        }
    }
    @Test void rejectsUnsupportedControlFlowAndInvalidTypes() {
        assertThrows(IllegalArgumentException.class,()->AttoIndexFactsV0.emit("fnc main() -> int { if true { return 1; } return 2; }","main.atto"));
        assertThrows(IllegalArgumentException.class,()->AttoIndexFactsV0.emit("fnc main() -> int { return missing; }","main.atto"));
    }
}

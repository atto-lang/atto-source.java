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
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        String result=AttoIndexFactsV0.emitV1(source,"main.atto");
        var records=result.lines().map(line->{try{return mapper.readTree(line);}catch(Exception e){throw new AssertionError(e);}}).toList();
        assertEquals("atto-index-facts-v1",records.getFirst().get("schema").asText());
        assertEquals("unknown",records.getFirst().get("precision").asText());
        assertTrue(records.stream().anyMatch(n->n.path("kind").asText().equals("function")&&n.path("id").asText().equals("identity/1")&&n.path("coverage").asText().equals("partial")));
        assertTrue(records.stream().anyMatch(n->n.path("kind").asText().equals("call")&&n.path("callee").asText().equals("identity/1")&&n.path("certainty").asText().equals("MAY")));
        assertTrue(records.stream().skip(1).allMatch(n->n.path("line").asInt(-1)==0));
    }
    @Test void rejectsUnsupportedControlFlowAndInvalidTypes() {
        assertThrows(IllegalArgumentException.class,()->AttoIndexFactsV0.emit("fnc main() -> int { if true { return 1; } return 2; }","main.atto"));
        assertThrows(IllegalArgumentException.class,()->AttoIndexFactsV0.emit("fnc main() -> int { return missing; }","main.atto"));
    }
}

package dev.oreslang.compiler;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static dev.oreslang.compiler.LinkedScalarMir.*;
import static org.junit.jupiter.api.Assertions.*;

final class LinkedScalarMirTest {
    private static Body body(int arity,Value result,Instruction... instructions) {
        return new Body(arity,List.of(instructions),result);
    }
    private static void rejects(Map<Integer,Body> bodies,int entry,int arity,String reason) {
        var e=assertThrows(IllegalArgumentException.class,()->emitVerified(bodies,entry,arity,true));
        assertTrue(e.getMessage().contains(reason),e::getMessage);
    }
    @Test void validOrderedDirectCallsAndCheckedArithmetic() {
        var bodies=Map.of(0,body(1,new Temporary(0),new Arithmetic(Op.ADD,new Parameter(0),new Constant(1))),
                1,body(1,new Temporary(0),new Call(0,List.of(new Parameter(0)))));
        String c=emitVerified(bodies,1,1,true);
        assertTrue(c.contains("__builtin_add_overflow(p0, INT64_C(1), &t0)"));
        assertTrue(c.contains("atto_f0(p0)"));
        assertTrue(c.contains("int64_t atto_guest(int64_t a0)"));
        assertEquals(c,emitVerified(new java.util.TreeMap<>(bodies),1,1,true));
    }
    @Test void rejectMalformedValueReferences() {
        rejects(Map.of(0,body(0,new Parameter(0))),0,0,"undefined value");
        rejects(Map.of(0,body(0,new Temporary(0))),0,0,"undefined value");
        rejects(Map.of(0,body(0,new Temporary(0),
                new Arithmetic(Op.ADD,new Temporary(0),new Constant(1)))),0,0,"undefined value");
        rejects(Map.of(0,body(1,new Parameter(-1))),0,1,"undefined value");
    }
    @Test void rejectMalformedCallsAndInventory() {
        rejects(Map.of(0,body(0,new Temporary(0),new Call(1,List.of()))),0,0,"call ABI");
        rejects(Map.of(0,body(0,new Temporary(0),new Call(1,List.of())),
                1,body(1,new Parameter(0))),0,0,"call ABI");
        rejects(Map.of(0,body(0,new Temporary(0),new Call(0,List.of()))),0,0,"recursive calls");
        rejects(Map.of(0,body(0,new Temporary(0),new Call(1,List.of())),
                1,body(0,new Temporary(0),new Call(0,List.of()))),0,0,"recursive calls");
        rejects(Map.of(1,body(0,new Constant(1))),1,0,"function inventory");
        rejects(Map.of(0,body(0,new Constant(1))),0,1,"entry inventory");
        rejects(Map.of(0,body(0,new Temporary(0),
                new Arithmetic(null,new Constant(1),new Constant(2)))),0,0,"arithmetic opcode");
    }
}

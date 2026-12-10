package dev.oreslang.compiler;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
final class CbcOwnershipMirV1Test {
    static Instruction i(Op op){return new Instruction(op,"r");}
    static Block b(String id,List<Instruction> instructions,String... next){return new Block(id,instructions,List.of(next));}
    static final List<Symbol> SYMS=List.of(new Symbol("r",Type.RESOURCE));
    static Verified good(Block... blocks){return validate(SYMS,List.of(blocks),"a");}
    static void bad(Block... blocks){assertThrows(IllegalArgumentException.class,()->good(blocks));}
    @Test void branchAndLoop() {
        good(b("a",List.of(i(Op.ACQUIRE)),"b","c"),b("b",List.of(i(Op.USE)),"d"),b("c",List.of(),"d"),b("d",List.of(i(Op.CONSUME))));
        good(b("a",List.of(i(Op.ACQUIRE)),"loop"),b("loop",List.of(i(Op.USE)),"loop","exit"),b("exit",List.of(i(Op.CONSUME))));
    }
    @Test void rejectInvalidCfg() {
        bad(b("a",List.of(i(Op.USE))));
        bad(b("a",List.of(i(Op.ACQUIRE),i(Op.ACQUIRE))));
        bad(b("a",List.of(i(Op.ACQUIRE),i(Op.CONSUME),i(Op.CONSUME))));
        bad(b("a",List.of(i(Op.ACQUIRE))));
        bad(b("a",List.of(i(Op.ACQUIRE)),"b","c"),b("b",List.of(i(Op.CONSUME)),"d"),b("c",List.of(),"d"),b("d",List.of()));
        bad(b("a",List.of(),"missing"));
        bad(b("a",List.of()),b("z",List.of()));
        bad(b("a",List.of(new Instruction(Op.USE,"unknown"))));
        bad(b("a",List.of(),"b","b"),b("b",List.of()));
        bad(b("a",List.of(i(Op.ACQUIRE)),"a"));
        assertThrows(IllegalArgumentException.class,()->validate(List.of(new Symbol("r",Type.I64)),List.of(b("a",List.of(i(Op.ACQUIRE)))),"a"));
        assertThrows(IllegalArgumentException.class,()->validate(List.of(SYMS.get(0),SYMS.get(0)),List.of(b("a",List.of())),"a"));
    }
    @Test void boundedWorkProbe() { CbcOwnershipMirBudgetProbe.main(new String[0]); }
    @Test void checkedExitProbe() { CbcCheckedExitMirProbe.main(new String[0]); }
    @Test void checkedExitParityProbe() throws Exception { CbcCheckedExitParityProbe.main(new String[0]); }
    @Test void immutableVerifiedInput() {
        var symbols=new ArrayList<>(SYMS);
        var ops=new ArrayList<>(List.of(i(Op.ACQUIRE),i(Op.CONSUME)));
        var blocks=new ArrayList<>(List.of(b("a",ops)));
        var verified=validate(symbols,blocks,"a");
        symbols.clear(); ops.clear(); blocks.clear();
        assertEquals(SYMS,verified.symbols()); assertEquals("a",verified.entry());
        assertEquals(2,verified.blocks().get(0).instructions().size());
        assertThrows(UnsupportedOperationException.class,()->verified.blocks().clear());
    }
}

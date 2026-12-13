package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;

final class CbcCheckedExitMirProbe {
    private static final List<Symbol> SYMS=List.of(new Symbol("r",Type.RESOURCE));
    private static final List<Instruction> ACQ=List.of(new Instruction(Op.ACQUIRE,"r"));
    private static final List<Instruction> DROP=List.of(new Instruction(Op.CONSUME,"r"));
    private static Node n(String id,Channel c,List<Instruction> ops,Exit exit,Edge... edges){return new Node(id,c,ops,List.of(edges),exit);}
    private static Edge e(String id,Event event){return new Edge(id,event);}
    private static void ok(Node... nodes){CbcCheckedExitMirV1.validate(SYMS,List.of(nodes),"a");}
    private static void bad(Node... nodes){try{ok(nodes);}catch(IllegalArgumentException expected){return;}throw new AssertionError("invalid graph admitted");}
    public static void main(String[] args){
        ok(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.THROW)),n("b",Channel.THROW,DROP,Exit.NONE,e("c",Event.HANDLE_THROW)),n("c",Channel.NORMAL,List.of(),Exit.RETURN));
        ok(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.RAISE)),n("b",Channel.RAISE,DROP,Exit.NONE,e("c",Event.HANDLE_RAISE)),n("c",Channel.NORMAL,List.of(),Exit.RETURN));
        ok(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.CANCEL)),n("b",Channel.CANCEL,DROP,Exit.CANCELLED));
        ok(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.PANIC)),n("b",Channel.PANIC,DROP,Exit.PANICKED));
        bad(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.THROW)),n("b",Channel.THROW,DROP,Exit.RETURN));
        bad(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.RAISE)),n("b",Channel.RAISE,DROP,Exit.NONE,e("c",Event.HANDLE_THROW)),n("c",Channel.NORMAL,List.of(),Exit.RETURN));
        bad(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.CANCEL)),n("b",Channel.CANCEL,List.of(),Exit.CANCELLED));
        bad(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.PANIC)),n("b",Channel.PANIC,DROP,Exit.NONE,e("c",Event.HANDLE_THROW)),n("c",Channel.NORMAL,List.of(),Exit.RETURN));
        bad(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.THROW)),n("b",Channel.THROW,List.of(),Exit.NONE,e("b",Event.KEEP),e("c",Event.HANDLE_THROW)),n("c",Channel.NORMAL,DROP,Exit.RETURN));
        bad(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.THROW)),n("b",Channel.NORMAL,DROP,Exit.RETURN));
        bad(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.THROW)),n("b",Channel.THROW,DROP,Exit.NONE,e("c",Event.HANDLE_THROW)),n("c",Channel.NORMAL,List.of(),Exit.NONE,e("d",Event.RAISE)),n("d",Channel.RAISE,List.of(),Exit.RETURN));
        bad(n("a",Channel.NORMAL,ACQ,Exit.NONE,e("b",Event.THROW),e("c",Event.KEEP)),n("b",Channel.THROW,DROP,Exit.NONE,e("c",Event.HANDLE_THROW)),n("c",Channel.NORMAL,DROP,Exit.RETURN));
        System.out.println("CBC_CHECKED_EXIT_PASS 4 positive / 8 negative controls");
    }
}

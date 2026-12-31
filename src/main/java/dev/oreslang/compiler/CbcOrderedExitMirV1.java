package dev.oreslang.compiler;

import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;

/** Restricted LIFO-only resource profile. No arbitrary ownership transfer,
 * source-effect completeness, destructor execution or physical reclamation. */
public final class CbcOrderedExitMirV1 {
    private CbcOrderedExitMirV1() {}
    public static final class Checked {
        private final CbcExitMirV1.Checked exit;
        private Checked(CbcExitMirV1.Checked exit){this.exit=exit;}
        public CbcExitMirV1.Checked exit(){return exit;}
    }
    public static Checked validate(List<Symbol> symbols,List<CbcExitMirV1.Node> nodes,String entry){
        // Reuse shape, handler, resource occupancy and work-budget checks.
        var exit=CbcExitMirV1.validate(symbols,nodes,entry);
        validateOrder(exit.projection());
        return new Checked(exit);
    }
    // Only a validated immutable occupancy graph can reach this shared check.
    static void validateOrder(Verified cfg){
        Map<String,Block> blocks=new HashMap<>();
        for(Block block:cfg.blocks())blocks.put(block.id(),block);
        Map<String,List<String>> incoming=new HashMap<>();
        Deque<String> todo=new ArrayDeque<>();
        incoming.put(cfg.entry(),List.of());todo.add(cfg.entry());
        while(!todo.isEmpty()){
            Block block=blocks.get(todo.removeFirst());
            var stack=new ArrayList<>(incoming.get(block.id()));
            for(Instruction i:block.instructions()){
                switch(i.op()){
                    case ACQUIRE -> stack.add(i.symbol());
                    case USE -> { /* Occupancy was independently validated. */ }
                    case CONSUME -> {
                        if(stack.isEmpty()||!stack.getLast().equals(i.symbol()))throw bad("non-LIFO consume");
                        stack.removeLast();
                    }
                }
            }
            if(block.successors().isEmpty()&&!stack.isEmpty())throw bad("live terminal resource");
            List<String> state=List.copyOf(stack);
            for(String successor:block.successors()){
                List<String> old=incoming.putIfAbsent(successor,state);
                if(old==null)todo.add(successor);
                else if(!old.equals(state))throw bad("inconsistent acquisition order at join");
            }
        }
    }
    private static IllegalArgumentException bad(String message){return new IllegalArgumentException("E_CBC_ORDER: "+message);}
}

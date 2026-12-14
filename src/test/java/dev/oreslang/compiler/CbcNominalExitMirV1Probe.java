package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;
public final class CbcNominalExitMirV1Probe {
    static final Set<String> TYPES=Set.of("A","B","C");
    static final List<String> TAGS=List.of("","A","B","C","Unknown");
    static final List<Symbol> SYMBOLS=List.of(new Symbol("r",Type.RESOURCE));
    static final List<Instruction> ACQ=List.of(new Instruction(Op.ACQUIRE,"r"));
    static final List<Instruction> DROP=List.of(new Instruction(Op.CONSUME,"r"));
    static TypedNode n(String id,Channel c,String pending,List<Instruction> ops,Exit end,String dst,Event ev,String tag){
        return new TypedNode(new Node(id,c,ops,dst==null?List.of():List.of(new Edge(dst,ev)),end),pending,dst==null?List.of():List.of(tag));
    }
    static boolean accepted(List<TypedNode> nodes){try{CbcNominalExitMirV1.validate(SYMBOLS,nodes,"entry",TYPES);return true;}catch(IllegalArgumentException e){return false;}}
    static void need(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args){
        int cases=0,pos=0;
        for(Channel ch:List.of(Channel.THROW,Channel.RAISE))for(String emit:TAGS)for(String first:TAGS)for(String second:TAGS)for(String keep:TAGS)for(String handle:TAGS){
            Event start=ch==Channel.THROW?Event.THROW:Event.RAISE,end=ch==Channel.THROW?Event.HANDLE_THROW:Event.HANDLE_RAISE;
            var graph=List.of(n("entry",Channel.NORMAL,"",ACQ,Exit.NONE,"p",start,emit),n("p",ch,first,List.of(),Exit.NONE,"q",Event.KEEP,keep),n("q",ch,second,DROP,Exit.NONE,"done",end,handle),n("done",Channel.NORMAL,"",List.of(),Exit.RETURN,null,null,null));
            boolean expected=TYPES.contains(emit)&&emit.equals(first)&&first.equals(second)&&second.equals(handle)&&keep.isEmpty();
            need(accepted(graph)==expected);cases++;if(expected)pos++;
        }
        for(Channel ch:List.of(Channel.PANIC,Channel.CANCEL))for(String pending:TAGS)for(String tag:TAGS){
            var graph=List.of(n("entry",Channel.NORMAL,"",ACQ,Exit.NONE,"p",ch==Channel.PANIC?Event.PANIC:Event.CANCEL,tag),n("p",ch,pending,DROP,ch==Channel.PANIC?Exit.PANICKED:Exit.CANCELLED,null,null,null));
            boolean expected=pending.isEmpty()&&tag.isEmpty();need(accepted(graph)==expected);cases++;if(expected)pos++;
        }
        // An error cannot disappear at a terminal or spin in an unresolved pending cycle.
        need(!accepted(List.of(n("entry",Channel.NORMAL,"",ACQ,Exit.NONE,"p",Event.THROW,"A"),n("p",Channel.THROW,"A",DROP,Exit.RETURN,null,null,null))));
        need(!accepted(List.of(n("entry",Channel.NORMAL,"",ACQ,Exit.NONE,"p",Event.RAISE,"A"),n("p",Channel.RAISE,"A",List.of(),Exit.NONE,"p",Event.KEEP,""))));
        need(!accepted(List.of(n("entry",Channel.NORMAL,"A",List.of(),Exit.RETURN,null,null,null))));
        System.out.printf("CBC_NOMINAL_EXIT_PASS cases=%d positive=%d negative=%d controls=3%n",cases,pos,cases-pos);
    }
}

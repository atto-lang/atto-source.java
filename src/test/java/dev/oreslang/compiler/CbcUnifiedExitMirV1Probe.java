package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;
public final class CbcUnifiedExitMirV1Probe {
    static final List<Symbol> SYMBOLS=List.of(new Symbol("a",Type.RESOURCE),new Symbol("b",Type.RESOURCE),new Symbol("c",Type.RESOURCE));
    static final Set<String> TYPES=Set.of("A","B");
    static final List<String> TAGS=List.of("A","B","Unknown","");
    static final List<List<String>> ORDERS=List.of(List.of("a","b","c"),List.of("a","c","b"),List.of("b","a","c"),List.of("b","c","a"),List.of("c","a","b"),List.of("c","b","a"));
    static List<Instruction> ops(List<String> order,Op op){return order.stream().map(s->new Instruction(op,s)).toList();}
    static TypedNode n(String id,Channel ch,String pending,List<Instruction> instructions,Exit exit,String target,Event event,String tag){
        return new TypedNode(new Node(id,ch,instructions,target==null?List.of():List.of(new Edge(target,event)),exit),pending,target==null?List.of():List.of(tag));
    }
    static boolean accepted(List<TypedNode> nodes){try{CbcUnifiedExitMirV1.validate(SYMBOLS,nodes,"entry",TYPES);return true;}catch(IllegalArgumentException e){return false;}}
    static void need(boolean ok){if(!ok)throw new AssertionError();}
    static boolean reverseOf(List<String> acquire,List<String> dispose){var rev=new ArrayList<>(acquire);Collections.reverse(rev);return rev.equals(dispose);}
    public static void main(String[] args){
        int cases=0,pos=0;
        for(Channel ch:List.of(Channel.THROW,Channel.RAISE))for(var order:ORDERS)for(var drop:ORDERS)for(int split=0;split<=3;split++)for(String emitted:TAGS)for(String handled:TAGS){
            Event emit=ch==Channel.THROW?Event.THROW:Event.RAISE,handle=ch==Channel.THROW?Event.HANDLE_THROW:Event.HANDLE_RAISE;
            var nodes=List.of(n("entry",Channel.NORMAL,"",ops(order,Op.ACQUIRE),Exit.NONE,"cleanup",emit,emitted),
                n("cleanup",ch,emitted,ops(drop.subList(0,split),Op.CONSUME),Exit.NONE,"handler",Event.KEEP,""),
                n("handler",ch,emitted,ops(drop.subList(split,3),Op.CONSUME),Exit.NONE,"done",handle,handled),
                n("done",Channel.NORMAL,"",List.of(),Exit.RETURN,null,null,null));
            boolean expected=TYPES.contains(emitted)&&emitted.equals(handled)&&reverseOf(order,drop);
            need(accepted(nodes)==expected);cases++;if(expected)pos++;
        }
        for(var a:ORDERS)for(var b:ORDERS)for(var drop:ORDERS)for(String tag:List.of("A","B")){
            var nodes=List.of(new TypedNode(new Node("entry",Channel.NORMAL,List.of(),List.of(new Edge("left",Event.KEEP),new Edge("right",Event.KEEP)),Exit.NONE),"",List.of("","")),
                n("left",Channel.NORMAL,"",ops(a,Op.ACQUIRE),Exit.NONE,"handler",Event.THROW,tag),
                n("right",Channel.NORMAL,"",ops(b,Op.ACQUIRE),Exit.NONE,"handler",Event.THROW,tag),
                n("handler",Channel.THROW,tag,ops(drop,Op.CONSUME),Exit.NONE,"done",Event.HANDLE_THROW,tag),
                n("done",Channel.NORMAL,"",List.of(),Exit.RETURN,null,null,null));
            boolean expected=a.equals(b)&&reverseOf(a,drop);need(accepted(nodes)==expected);cases++;if(expected)pos++;
        }
        // Panic/cancel have no nominal tag, but still require ordered terminal disposal.
        for(Channel ch:List.of(Channel.PANIC,Channel.CANCEL))for(var a:ORDERS)for(var d:ORDERS){
            var nodes=List.of(n("entry",Channel.NORMAL,"",ops(a,Op.ACQUIRE),Exit.NONE,"terminal",ch==Channel.PANIC?Event.PANIC:Event.CANCEL,""),
                n("terminal",ch,"",ops(d,Op.CONSUME),ch==Channel.PANIC?Exit.PANICKED:Exit.CANCELLED,null,null,null));
            boolean expected=reverseOf(a,d);need(accepted(nodes)==expected);cases++;if(expected)pos++;
        }
        need(cases==5112&&pos==120);
        System.out.printf("CBC_UNIFIED_EXIT_PASS cases=%d positive=%d negative=%d%n",cases,pos,cases-pos);
    }
}

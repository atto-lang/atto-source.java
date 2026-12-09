package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;
import static dev.oreslang.compiler.CbcNominalExitMirV1.*;
/** Canonical case keys and observed decisions, not aggregate-only parity. */
public final class CbcUnifiedTraceV1Probe {
    static final List<Symbol> SYMBOLS=List.of(new Symbol("a",Type.RESOURCE),new Symbol("b",Type.RESOURCE),new Symbol("c",Type.RESOURCE));
    static final Set<String> TYPES=Set.of("A","B");
    static final List<String> TAGS=List.of("A","B","Unknown","");
    static final List<List<String>> ORDERS=List.of(List.of("a","b","c"),List.of("a","c","b"),List.of("b","a","c"),List.of("b","c","a"),List.of("c","a","b"),List.of("c","b","a"));
    static List<Instruction> ops(List<String> order,Op op){return order.stream().map(s->new Instruction(op,s)).toList();}
    static TypedNode n(String id,Channel ch,String pending,List<Instruction> instructions,Exit exit,String target,Event event,String tag){
        return new TypedNode(new Node(id,ch,instructions,target==null?List.of():List.of(new Edge(target,event)),exit),pending,target==null?List.of():List.of(tag));
    }
    static boolean accepted(List<TypedNode> nodes){try{CbcUnifiedExitMirV1.validate(SYMBOLS,nodes,"entry",TYPES);return true;}catch(IllegalArgumentException e){return false;}}
    static void emit(String key,List<TypedNode> nodes){System.out.println(key+"\t"+(accepted(nodes)?1:0));}
    static String order(List<String> s){return String.join("",s);}
    static String tag(String s){return s.isEmpty()?"0":s.equals("Unknown")?"3":s.equals("A")?"1":"2";}
    public static void main(String[] args){
        for(Channel ch:List.of(Channel.THROW,Channel.RAISE))for(var a:ORDERS)for(var d:ORDERS)for(int split=0;split<=3;split++)for(String emitted:TAGS)for(String handled:TAGS){
            Event e=ch==Channel.THROW?Event.THROW:Event.RAISE,h=ch==Channel.THROW?Event.HANDLE_THROW:Event.HANDLE_RAISE;
            var nodes=List.of(n("entry",Channel.NORMAL,"",ops(a,Op.ACQUIRE),Exit.NONE,"cleanup",e,emitted),
                n("cleanup",ch,emitted,ops(d.subList(0,split),Op.CONSUME),Exit.NONE,"handler",Event.KEEP,""),
                n("handler",ch,emitted,ops(d.subList(split,3),Op.CONSUME),Exit.NONE,"done",h,handled),
                n("done",Channel.NORMAL,"",List.of(),Exit.RETURN,null,null,null));
            emit("E\t"+ch.name()+"\t"+order(a)+"\t"+order(d)+"\t"+split+"\t"+tag(emitted)+"\t"+tag(handled),nodes);
        }
        for(var a:ORDERS)for(var b:ORDERS)for(var d:ORDERS)for(String t:List.of("A","B")){
            var nodes=List.of(new TypedNode(new Node("entry",Channel.NORMAL,List.of(),List.of(new Edge("left",Event.KEEP),new Edge("right",Event.KEEP)),Exit.NONE),"",List.of("","")),
                n("left",Channel.NORMAL,"",ops(a,Op.ACQUIRE),Exit.NONE,"handler",Event.THROW,t),
                n("right",Channel.NORMAL,"",ops(b,Op.ACQUIRE),Exit.NONE,"handler",Event.THROW,t),
                n("handler",Channel.THROW,t,ops(d,Op.CONSUME),Exit.NONE,"done",Event.HANDLE_THROW,t),
                n("done",Channel.NORMAL,"",List.of(),Exit.RETURN,null,null,null));
            emit("J\t"+order(a)+"\t"+order(b)+"\t"+order(d)+"\t"+tag(t),nodes);
        }
        for(Channel ch:List.of(Channel.PANIC,Channel.CANCEL))for(var a:ORDERS)for(var d:ORDERS){
            var nodes=List.of(n("entry",Channel.NORMAL,"",ops(a,Op.ACQUIRE),Exit.NONE,"terminal",ch==Channel.PANIC?Event.PANIC:Event.CANCEL,""),
                n("terminal",ch,"",ops(d,Op.CONSUME),ch==Channel.PANIC?Exit.PANICKED:Exit.CANCELLED,null,null,null));
            emit("T\t"+ch.name()+"\t"+order(a)+"\t"+order(d),nodes);
        }
    }
}

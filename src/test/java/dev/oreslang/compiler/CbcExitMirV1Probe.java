package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcExitMirV1.*;
public final class CbcExitMirV1Probe {
    private static final List<Symbol> SYMBOLS=List.of(new Symbol("a",Type.RESOURCE),new Symbol("b",Type.RESOURCE),new Symbol("c",Type.RESOURCE));
    private static void need(boolean b){if(!b)throw new AssertionError();}
    private static List<String> names(int mask){var out=new ArrayList<String>();for(int i=0;i<3;i++)if((mask&(1<<i))!=0)out.add(SYMBOLS.get(i).name());return out;}
    private static List<Instruction> ops(int mask,Op op){return names(mask).stream().map(s->new Instruction(op,s)).toList();}
    private static Node node(String id,Role role,List<Instruction> ops,Edge... edges){return new Node(id,role,ops,List.of(edges));}
    private static boolean accepted(List<Node> graph){try{CbcExitMirV1.validate(SYMBOLS,graph,"entry");return true;}catch(IllegalArgumentException e){return false;}}
    public static void main(String[] args){
        int cases=0,positive=0,negative=0;
        for(Kind kind:Kind.values())for(int live=0;live<8;live++)for(int cleanup=0;cleanup<8;cleanup++)for(int remain=0;remain<8;remain++){
            boolean terminal=kind==Kind.RETURN||kind==Kind.PANIC||kind==Kind.CANCEL;
            Role role=kind==Kind.THROW?Role.THROW_HANDLER:kind==Kind.RAISE?Role.RAISE_HANDLER:Role.ORDINARY;
            Node root=node("entry",Role.ORDINARY,ops(live,Op.ACQUIRE),new Edge(kind,terminal?null:"target",names(cleanup)));
            List<Node> graph=terminal?List.of(root):List.of(root,node("target",role,List.of(),new Edge(Kind.RETURN,null,names(remain))));
            boolean expected=(cleanup&~live)==0&&(terminal?cleanup==live:remain==(live&~cleanup));
            need(accepted(graph)==expected);cases++;if(expected)positive++;else negative++;
        }
        // Two distinct paths to a common handler must agree on ownership.
        for(int left=0;left<8;left++)for(int right=0;right<8;right++)for(int finalDrop=0;finalDrop<8;finalDrop++){
            var root=node("entry",Role.ORDINARY,ops(7,Op.ACQUIRE),new Edge(Kind.THROW,"handler",names(left)),new Edge(Kind.THROW,"handler",names(right)));
            var handler=node("handler",Role.THROW_HANDLER,List.of(),new Edge(Kind.RETURN,null,names(finalDrop)));
            boolean expected=left==right&&finalDrop==(7&~left);
            need(accepted(List.of(root,handler))==expected);cases++;if(expected)positive++;else negative++;
        }
        for(Kind kind:List.of(Kind.THROW,Kind.RAISE,Kind.NEXT))need(!accepted(List.of(node("entry",Role.ORDINARY,List.of(),new Edge(kind,null,List.of())))));
        need(!accepted(List.of(node("entry",Role.ORDINARY,List.of(),new Edge(Kind.THROW,"handler",List.of())),node("handler",Role.RAISE_HANDLER,List.of(),new Edge(Kind.RETURN,null,List.of())))));
        need(!accepted(List.of(node("entry",Role.ORDINARY,ops(1,Op.ACQUIRE),new Edge(Kind.RETURN,null,List.of("a","a"))))));
        need(!accepted(List.of(node("entry",Role.ORDINARY,List.of(),new Edge(Kind.PANIC,"entry",List.of())))));
        need(!accepted(List.of(node("entry",Role.ORDINARY,List.of(),new Edge(Kind.CANCEL,"entry",List.of())))));
        System.out.printf("CBC_EXIT_PASS cases=%d positive=%d negative=%d controls=7%n",cases,positive,negative);
    }
}

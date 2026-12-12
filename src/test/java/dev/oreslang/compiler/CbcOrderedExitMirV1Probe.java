package dev.oreslang.compiler;
import java.util.*;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcExitMirV1.*;
public final class CbcOrderedExitMirV1Probe {
    private static final List<Symbol> SYMBOLS=List.of(new Symbol("a",Type.RESOURCE),new Symbol("b",Type.RESOURCE),new Symbol("c",Type.RESOURCE));
    private static final List<String> NAMES=List.of("a","b","c");
    private static void need(boolean ok){if(!ok)throw new AssertionError();}
    private static List<List<String>> sequences(){
        List<List<String>> all=new ArrayList<>();all.add(List.of());
        for(String a:NAMES){all.add(List.of(a));for(String b:NAMES){all.add(List.of(a,b));for(String c:NAMES)all.add(List.of(a,b,c));}}
        return all;
    }
    private static List<Instruction> acquire(List<String> order){return order.stream().map(s->new Instruction(Op.ACQUIRE,s)).toList();}
    private static Node node(String id,Role role,List<Instruction> ops,Edge... edges){return new Node(id,role,ops,List.of(edges));}
    private static boolean accepted(List<Node> graph){try{CbcOrderedExitMirV1.validate(SYMBOLS,graph,"entry");return true;}catch(IllegalArgumentException e){return false;}}
    private static boolean ordered(List<String> live,List<String> cleanup,List<String> rest,boolean terminal){
        // Independent oracle: compare concatenated cleanup with reversed acquisition order.
        var expected=new ArrayList<>(live);Collections.reverse(expected);
        var actual=new ArrayList<>(cleanup);if(!terminal)actual.addAll(rest);
        return expected.equals(actual);
    }
    public static void main(String[] args){
        var all=sequences();var unique=all.stream().filter(s->new HashSet<>(s).size()==s.size()).toList();
        int cases=0,positive=0,negative=0;
        for(Kind kind:Kind.values())for(var live:unique)for(var cleanup:all)for(var rest:all){
            boolean terminal=kind==Kind.RETURN||kind==Kind.PANIC||kind==Kind.CANCEL;
            Role role=kind==Kind.THROW?Role.THROW_HANDLER:kind==Kind.RAISE?Role.RAISE_HANDLER:Role.ORDINARY;
            Node root=node("entry",Role.ORDINARY,acquire(live),new Edge(kind,terminal?null:"target",cleanup));
            var graph=terminal?List.of(root):List.of(root,node("target",role,List.of(),new Edge(Kind.RETURN,null,rest)));
            boolean expected=ordered(live,cleanup,rest,terminal);
            need(accepted(graph)==expected);cases++;if(expected)positive++;else negative++;
        }
        var full=unique.stream().filter(s->s.size()==3).toList();
        for(var a:full)for(var b:full)for(var drop:full){
            var graph=List.of(node("entry",Role.ORDINARY,List.of(),new Edge(Kind.NEXT,"left",List.of()),new Edge(Kind.NEXT,"right",List.of())),
                node("left",Role.ORDINARY,acquire(a),new Edge(Kind.THROW,"handler",List.of())),
                node("right",Role.ORDINARY,acquire(b),new Edge(Kind.THROW,"handler",List.of())),
                node("handler",Role.THROW_HANDLER,List.of(),new Edge(Kind.RETURN,null,drop)));
            boolean expected=a.equals(b)&&ordered(a,drop,List.of(),true);
            need(accepted(graph)==expected);cases++;if(expected)positive++;else negative++;
        }
        // Stable loop with a temporary resource; reversed-order backedge must fail.
        var stable=List.of(node("entry",Role.ORDINARY,acquire(List.of("a","b")),new Edge(Kind.NEXT,"loop",List.of())),
            node("loop",Role.ORDINARY,acquire(List.of("c")),new Edge(Kind.NEXT,"loop",List.of("c")),new Edge(Kind.RETURN,null,List.of("c","b","a"))));
        need(accepted(stable));
        var unstable=List.of(node("entry",Role.ORDINARY,acquire(List.of("a","b")),new Edge(Kind.NEXT,"loop",List.of())),
            node("loop",Role.ORDINARY,List.of(new Instruction(Op.CONSUME,"b"),new Instruction(Op.CONSUME,"a"),new Instruction(Op.ACQUIRE,"b"),new Instruction(Op.ACQUIRE,"a")),new Edge(Kind.NEXT,"loop",List.of()),new Edge(Kind.RETURN,null,List.of("a","b"))));
        need(!accepted(unstable));
        System.out.printf("CBC_ORDER_PASS cases=%d positive=%d negative=%d loop_controls=2%n",cases,positive,negative);
    }
}

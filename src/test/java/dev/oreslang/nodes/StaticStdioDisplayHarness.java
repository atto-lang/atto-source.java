package dev.oreslang.nodes;
import java.util.*;
import java.nio.charset.StandardCharsets;
final class StaticStdioDisplayHarness {
    static int count, negative;
    static void check(boolean b) { if (!b) throw new AssertionError(); }
    static String render(List<?> v, boolean lf, boolean space) { return StaticStdioDisplay.format(v,lf,space,String::valueOf); }
    static void visit(List<Object> xs) {
        for (int mode=0;mode<3;mode++) {
            boolean lf=mode!=0, spaced=mode==2;
            String expected=String.join(spaced?" ":"",xs.stream().map(String::valueOf).toList())+(lf?"\n":"");
            check(render(xs,lf,spaced).equals(expected)); count++;
        }
        if(xs.size()<4) for(Object v:List.of("","a","é","\0","\n","😀",true,-42L)) { var next=new ArrayList<>(xs);next.add(v);visit(next); }
    }
    static void rejects(List<?> args,boolean lf,boolean space) { try { render(args,lf,space); throw new AssertionError("accepted invalid value"); } catch(IllegalArgumentException expected) { negative++; } }
    public static void main(String[] args) {
        visit(List.of());
        check(render(List.of("a".repeat(65536)),false,false).getBytes(StandardCharsets.UTF_8).length==65536);
        check(render(List.of("😀".repeat(16384)),false,false).getBytes(StandardCharsets.UTF_8).length==65536);
        check(render(List.of("é".repeat(32767),""),true,true).getBytes(StandardCharsets.UTF_8).length==65536);
        rejects(List.of("a".repeat(65536)),true,false);
        rejects(List.of("😀".repeat(16385)),false,false);
        rejects(List.of("é".repeat(32768),""),false,true);
        rejects(List.of("\uD800"),false,false);
        rejects(List.of("\uDC00"),true,true);
        rejects(Collections.nCopies(33,"x"),true,true);
        check(render(Collections.nCopies(32,""),true,true).equals(" ".repeat(31)+"\n"));
        System.out.printf("%d exhaustive cases, %d negatives, 4 boundary assertions%n",count,negative);
    }
}

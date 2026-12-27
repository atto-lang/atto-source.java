import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1.*;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2.*;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV3;
import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate.Receipt;
import java.nio.file.*;
import java.util.*;

public final class CheckedStringObligationV3Witness {
    static void require(boolean b){if(!b)throw new AssertionError();}
    static String d(char c){return String.valueOf(c).repeat(64);}
    static Receipt receipt(DescribedEntry e,String s,Context c){var o=CheckedStringObligationV3.obligation(e,s,c);return new Receipt(o.key(),"passed",o.execute());}
    public static void main(String[] args)throws Exception {
        var a=new DescribedEntry(new Entry(d('0'),d('5'),d('3'),d('4'),new byte[]{13,10,0}),new byte[]{1});
        var b=new DescribedEntry(new Entry(d('1'),d('5'),d('3'),d('4'),new byte[]{13,10,0}),new byte[]{2});
        var census=List.of(a,b);String source=d('a'),other=d('b');
        Path parent=Files.createTempDirectory("atto-v3-gate");int checks=0;
        try {
            Path root=parent.resolve("v3"),stale=parent.resolve("stale"),legacy=parent.resolve("v2"),empty=parent.resolve("empty");
            CheckedStringBundleV1.publishSourceBound(root,census,source);CheckedStringBundleV1.publishSourceBound(stale,census,other);
            CheckedStringBundleV1.publishDescribed(legacy,census);CheckedStringBundleV1.publishSourceBound(empty,List.of(),source);
            for(var level:Level.values()){
                var ctx=new Context(d('6'),d('7'),d('8'),level);var r=List.of(receipt(a,source,ctx),receipt(b,source,ctx));
                System.out.println(level+" "+r.getFirst().key());
                var pool=List.of(r.get(0),r.get(1),receipt(a,other,ctx),receipt(b,other,ctx),new Receipt(CheckedStringObligationV2.obligation(a,ctx).key(),"passed",ctx.level()==Level.EXECUTE),new Receipt(r.getFirst().key(),"failed",r.getFirst().originalExecuted()),new Receipt(r.getFirst().key(),"passed",!r.getFirst().originalExecuted()));
                for(var x:pool)for(var y:pool)for(var dir:List.of(root,stale,legacy))for(var s:List.of(source,other)){
                    var rr=List.of(x,y);require(CheckedStringObligationV3.completePublished(dir,census,s,ctx,rr)==((dir.equals(root)&&s.equals(source)&&rr.containsAll(r)) || (dir.equals(stale)&&s.equals(other)&&rr.containsAll(List.of(pool.get(2),pool.get(3))))));checks++;
                }
                require(CheckedStringObligationV3.completePublished(empty,List.of(),source,ctx,List.of()));
                require(!CheckedStringObligationV3.completePublished(empty,List.of(),other,ctx,List.of()));
                require(!CheckedStringObligationV3.completePublished(root,List.of(a,a),source,ctx,List.of(r.getFirst(),r.getFirst())));
                require(!CheckedStringObligationV3.completePublished(root,census,"bad",ctx,r));
                require(!CheckedStringObligationV3.completePublished(root,census,source,new Context(d('6'),d('7'),d('9'),level),r));
            }
        }finally{try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
        System.out.println(checks+" v3 source/version/receipt combinations; empty inventory and context controls");
    }
}

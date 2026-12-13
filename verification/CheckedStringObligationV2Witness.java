import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1.*;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2.*;
import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate.Receipt;
import java.util.List;

public final class CheckedStringObligationV2Witness {
    static void require(boolean b){if(!b)throw new AssertionError();}
    static String d(char c){return String.valueOf(c).repeat(64);}
    static DescribedEntry item(char id,byte m){return new DescribedEntry(new Entry(d(id),d('5'),d('3'),d('4'),new byte[]{13,10,0}),new byte[]{m});}
    static Receipt receipt(DescribedEntry item,Context ctx){var o=CheckedStringObligationV2.obligation(item,ctx);return new Receipt(o.key(),"passed",o.execute());}
    public static void main(String[] args){
        var a=item('0',(byte)1);var b=item('1',(byte)2);var c=item('2',(byte)3);var census=List.of(a,b,c);
        int cases=0;
        for(var level:Level.values()){
            var ctx=new Context(d('6'),d('7'),d('8'),level);
            var r=List.of(receipt(a,ctx),receipt(b,ctx),receipt(c,ctx));
            require(CheckedStringObligationV2.complete(census,ctx,r.reversed()));
            require(!CheckedStringObligationV2.complete(List.of(a,item('1',(byte)9),c),ctx,r));
            require(!CheckedStringObligationV2.complete(List.of(a,a,c),ctx,List.of(r.getFirst(),r.getFirst(),r.getLast())));
            var pool=List.of(r.get(0),r.get(1),r.get(2),new Receipt(r.get(0).key(),"failed",r.get(0).originalExecuted()),new Receipt(r.get(0).key(),"passed",!r.get(0).originalExecuted()),new Receipt(d('f'),"passed",false));
            for(var x:pool)for(var y:pool)for(var z:pool){
                var receipts=List.of(x,y,z);boolean expected=receipts.containsAll(r);
                require(CheckedStringObligationV2.complete(census,ctx,receipts)==expected);cases++;
            }
            System.out.println(level+" "+r.getFirst().key());
        }
        var ctx=new Context(d('6'),d('7'),d('8'),Level.PREPARE);
        require(CheckedStringObligationV2.complete(List.of(),ctx,List.of()));
        require(!CheckedStringObligationV2.complete(List.of(),null,List.of()));
        require(!CheckedStringObligationV2.complete(List.of(new DescribedEntry(new Entry(d('0'),d('5'),d('3'),d('4'),new byte[16777216]),new byte[]{1})),ctx,List.of()));
        System.out.println(cases+" receipt sequences");
    }
}

import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate;
import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate.Obligation;
import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate.Receipt;
import java.util.ArrayList;
import java.util.List;

public final class CheckedStringReceiptGateWitness {
    static final List<Obligation> EXPECTED = List.of(new Obligation("1".repeat(64),false),new Obligation("2".repeat(64),false),new Obligation("3".repeat(64),true));
    static final List<Receipt> POOL = List.of(new Receipt(EXPECTED.get(0).key(),"passed",false),new Receipt(EXPECTED.get(1).key(),"passed",false),new Receipt(EXPECTED.get(2).key(),"passed",true),new Receipt(EXPECTED.get(0).key(),"failed",false),new Receipt(EXPECTED.get(1).key(),"not_verified",false),new Receipt(EXPECTED.get(2).key(),"passed",false),new Receipt("f".repeat(64),"passed",false),new Receipt(EXPECTED.get(1).key(),"passed",null),new Receipt("bad","passed",false));
    static int cases, accepts;
    static void visit(List<Receipt> receipts, int mask, boolean distinct) {
        boolean want = receipts.size()==3 && distinct && mask==7;
        boolean actual = CheckedStringReceiptGate.complete(EXPECTED,receipts);
        if (actual != want) throw new AssertionError(receipts);
        cases++; if (actual) accepts++;
        if (receipts.size()==4) return;
        for (int i=0;i<POOL.size();i++) {
            var next=new ArrayList<>(receipts);next.add(POOL.get(i));
            visit(next,mask|(1<<i),distinct && (mask&(1<<i))==0);
        }
    }
    public static void main(String[] args) {
        visit(List.of(),0,true);
        if (cases!=7381 || accepts!=6 || !CheckedStringReceiptGate.complete(List.of(),List.of()) || CheckedStringReceiptGate.complete(null,List.of()) || CheckedStringReceiptGate.complete(List.of(EXPECTED.getFirst(),EXPECTED.getFirst()),List.of(POOL.getFirst(),POOL.getFirst()))) throw new AssertionError("boundary");
        System.out.println(cases+" sequences, "+accepts+" exact accepted permutations, boundary controls passed");
    }
}

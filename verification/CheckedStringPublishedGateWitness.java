import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1.*;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2.*;
import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate.Receipt;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeMap;
import java.util.Comparator;

public final class CheckedStringPublishedGateWitness {
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    static String d(char c){return String.valueOf(c).repeat(64);}
    static DescribedEntry item(char id,byte m){return new DescribedEntry(new Entry(d(id),d('5'),d('3'),d('4'),new byte[]{13,10,0}),new byte[]{m});}
    public static void main(String[] args)throws Exception {
        var census=List.of(item('0',(byte)1),item('1',(byte)2));
        var ctx=new Context(d('6'),d('7'),d('8'),Level.PREPARE);
        var receipts=census.stream().map(e->new Receipt(CheckedStringObligationV2.obligation(e,ctx).key(),"passed",false)).toList();
        Path parent=Files.createTempDirectory("atto-published-gate"),root=parent.resolve("out");
        try {
            CheckedStringBundleV1.publishDescribed(root,census);
            var expected=new TreeMap<String,byte[]>();
            try(var files=Files.list(root)){for(Path p:files.toList())expected.put(p.getFileName().toString(),Files.readAllBytes(p));}
            int count=0;
            for(int mask=0;mask<243;mask++) {
                try(var files=Files.list(root)){for(Path p:files.toList())Files.delete(p);}
                int code=mask;boolean valid=true;
                for(var e:expected.entrySet()) {
                    int state=code%3;code/=3;valid &= state==1;
                    if(state==1)Files.write(root.resolve(e.getKey()),e.getValue());
                    if(state==2){byte[] wrong=e.getValue().clone();wrong[0]^=1;Files.write(root.resolve(e.getKey()),wrong);}
                }
                for(boolean extra:List.of(false,true)) {
                    if(extra)Files.writeString(root.resolve("extra"),"");
                    require(CheckedStringBundleV1.matchesDescribed(root,census)==(valid&&!extra));
                    require(CheckedStringObligationV2.complete(census,ctx,receipts));
                    require(CheckedStringObligationV2.completePublished(root,census,ctx,receipts)==(valid&&!extra));
                    require(!CheckedStringObligationV2.completePublished(root,census,ctx,List.of(receipts.getFirst(),receipts.getFirst())));
                    require(!CheckedStringObligationV2.completePublished(root,census,new Context(d('6'),d('7'),d('9'),Level.PREPARE),receipts));
                    count++;if(extra)Files.delete(root.resolve("extra"));
                }
            }
            try(var files=Files.list(root)){for(Path p:files.toList())Files.delete(p);}
            for(var e:expected.entrySet())Files.write(root.resolve(e.getKey()),e.getValue());
            require(CheckedStringBundleV1.matchesDescribed(root,census.reversed()));
            require(CheckedStringObligationV2.completePublished(root,census.reversed(),ctx,receipts));
            require(!CheckedStringObligationV2.completePublished(root,List.of(item('0',(byte)9),census.getLast()),ctx,receipts));
            require(!CheckedStringObligationV2.completePublished(root,List.of(census.getFirst(),census.getFirst()),ctx,receipts));
            require(!CheckedStringObligationV2.completePublished(root,null,ctx,receipts));
            require(!CheckedStringBundleV1.matchesDescribed(root,census.subList(0,1)));
            Path side=root.resolve(d('0')+".metadata");Files.delete(side);Files.createSymbolicLink(side,Path.of("/dev/null"));
            require(!CheckedStringBundleV1.matchesDescribed(root,census));
            Path alias=parent.resolve("alias");Files.createSymbolicLink(alias,root);require(!CheckedStringBundleV1.matchesDescribed(alias,census));
            require(!CheckedStringBundleV1.matchesDescribed(parent.resolve("missing"),census));
            System.out.println(count+" exact inventory cases, stale census, symlink and missing-root controls");
        }finally{try(var files=Files.walk(parent)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}

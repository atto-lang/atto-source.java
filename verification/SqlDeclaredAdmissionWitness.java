import dev.oreslang.parser.SqlNamedSchemaUnitV1;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2.*;
import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate.Receipt;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Comparator;

public final class SqlDeclaredAdmissionWitness {
    static void require(boolean b){if(!b)throw new AssertionError();}
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static final String SOURCE="define schema alpha as define table a as pub val int id; end end\nsql<schema=alpha>\"select id from a\";\nsql<schema=alpha>\"select id from a\";";
    public static void main(String[] args)throws Exception{
        Path parent=Files.createTempDirectory("atto-declared-admission");
        try{
            var root=parent.resolve("out");
            var result=SqlNamedSchemaUnitV1.checkDeclared("demo","unit.atto",bytes(SOURCE));
            require(!Files.exists(root) && result.entries().size()==2);
            SqlNamedSchemaUnitV1.exportDeclared(root,"demo","unit.atto",bytes(SOURCE));
            for(var level:Level.values()){
                var ctx=new Context("1".repeat(64),"2".repeat(64),"3".repeat(64),level);
                // Synthetic receipts exercise the admission contract only, not an engine.
                var receipts=result.entries().stream().map(e->{var o=CheckedStringObligationV2.obligation(e,ctx);return new Receipt(o.key(),"passed",o.execute());}).toList();
                var fresh=SqlNamedSchemaUnitV1.checkDeclared("demo","unit.atto",bytes(SOURCE));
                require(CheckedStringObligationV2.completePublished(root,fresh.entries(),ctx,receipts));
                for(String changed:List.of(SOURCE+" ",SOURCE.replace("int id","String? id"),SOURCE.replace("schema=alpha>","schema=alpha,trim=true>"),SOURCE.substring(0,SOURCE.lastIndexOf('\n')))){
                    var stale=SqlNamedSchemaUnitV1.checkDeclared("demo","unit.atto",bytes(changed));
                    require(!CheckedStringObligationV2.completePublished(root,stale.entries(),ctx,receipts));
                }
                var other=SqlNamedSchemaUnitV1.checkDeclared("demo","other.atto",bytes(SOURCE));
                require(!CheckedStringObligationV2.completePublished(root,other.entries(),ctx,receipts));
                require(!CheckedStringObligationV2.completePublished(root,fresh.entries(),ctx,List.of(receipts.getFirst(),receipts.getFirst())));
                Path file=root.resolve(fresh.entries().getFirst().entry().literal()+".metadata");
                byte[] data=Files.readAllBytes(file);Files.writeString(file,"changed");
                require(!CheckedStringObligationV2.completePublished(root,fresh.entries(),ctx,receipts));Files.write(file,data);
            }
            System.out.println("4 valid levels, 28 stale source/path/receipt/artifact controls; synthetic receipts only");
        }finally{try(var files=Files.walk(parent)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}

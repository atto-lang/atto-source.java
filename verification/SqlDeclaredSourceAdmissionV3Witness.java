import dev.oreslang.compiler.sql.SqlSourceCensusV1;
import dev.oreslang.compiler.sql.SqlCheckedExportCli;
import dev.oreslang.compiler.sql.SqlDeclaredSourceAdmissionV3;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2.*;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV3;
import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate.Receipt;
import dev.oreslang.parser.SqlNamedSchemaUnitV1;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class SqlDeclaredSourceAdmissionV3Witness {
    static void require(boolean b){if(!b)throw new AssertionError();}
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static final String PREFIX="define schema alpha as define table a as pub val int id; end end\n";
    public static void main(String[] args)throws Exception {
        Path parent=Files.createTempDirectory("atto-declared-v3");int checks=0;
        try {
            for(String text:List.of(PREFIX,PREFIX+"sql<schema=alpha>\"select id from a\";\nsql<schema=alpha>\"select id from a\";")){
                byte[] source=bytes(text);var census=SqlNamedSchemaUnitV1.checkDeclared("demo","unit.atto",source);
                var identity=new SqlSourceCensusV1.Source("demo","unit.atto",source).snapshotIdentity();
                Path file=parent.resolve("unit.atto"),root=parent.resolve("out"+census.entries().size());Files.write(file,source);
                require(SqlCheckedExportCli.run(new String[]{"--emit-source-bound-strings","demo","unit.atto",file.toString(),root.toString()},System.out,System.err)==0);
                for(var level:Level.values()){
                    var ctx=new Context("6".repeat(64),"7".repeat(64),"8".repeat(64),level);
                    var receipts=census.entries().stream().map(e->{var o=CheckedStringObligationV3.obligation(e,identity,ctx);return new Receipt(o.key(),"passed",o.execute());}).toList();
                    require(SqlDeclaredSourceAdmissionV3.complete(root,"demo","unit.atto",source,ctx,receipts));checks++;
                    for(String changed:List.of(text+" ",text.replace("int id","String? id"),text+"broken")){
                        require(!SqlDeclaredSourceAdmissionV3.complete(root,"demo","unit.atto",bytes(changed),ctx,receipts));checks++;
                    }
                    require(!SqlDeclaredSourceAdmissionV3.complete(root,"other","unit.atto",source,ctx,receipts));checks++;
                    require(!SqlDeclaredSourceAdmissionV3.complete(root,"demo","other.atto",source,ctx,receipts));checks++;
                    require(!SqlDeclaredSourceAdmissionV3.complete(root,"demo","unit.atto",new byte[]{(byte)255},ctx,receipts));checks++;
                    Path manifest=root.resolve("manifest.json");byte[] original=Files.readAllBytes(manifest);Files.writeString(manifest,"{}");
                    require(!SqlDeclaredSourceAdmissionV3.complete(root,"demo","unit.atto",source,ctx,receipts));checks++;Files.write(manifest,original);
                }
            }
            System.out.println(checks+" actual CLI/source admission checks, synthetic receipts only");
        }finally{try(var paths=Files.walk(parent)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
}

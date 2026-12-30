package dev.oreslang.compiler.sql;

import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV2;
import dev.oreslang.compiler.checkedstrings.CheckedStringObligationV3;
import dev.oreslang.compiler.checkedstrings.CheckedStringReceiptGate;
import dev.oreslang.parser.SqlNamedSchemaUnitV1;
import java.nio.file.Path;
import java.util.List;

/** Recheck a restricted declared SQL source unit and admit its v3 bundle and trusted receipts.
 * Does not authenticate evidence, run SQL, or attest general AttoLang programs.
 */
public final class SqlDeclaredSourceAdmissionV3 {
    private SqlDeclaredSourceAdmissionV3() { }
    public static boolean complete(Path destination,String pkg,String path,byte[] source,
            CheckedStringObligationV2.Context context,List<CheckedStringReceiptGate.Receipt> receipts) {
        if(source==null || source.length>65536 || destination==null || context==null || receipts==null) return false;
        try {
            byte[] snapshot=source.clone();
            var census=SqlNamedSchemaUnitV1.checkDeclared(pkg,path,snapshot);
            String identity=new SqlSourceCensusV1.Source(pkg,path,snapshot).snapshotIdentity();
            return CheckedStringObligationV3.completePublished(destination,census.entries(),identity,context,receipts);
        } catch(IllegalArgumentException | SqlQueryCheckerV1.SqlCheckException e) {return false;}
    }
}

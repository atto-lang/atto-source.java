package dev.oreslang.compiler.checkedstrings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.nio.file.Path;

/** V3 binds an independently determined source snapshot to each V2 obligation.
 * Receipts must be trusted externally; an empty census makes no engine claim.
 */
public final class CheckedStringObligationV3 {
    private CheckedStringObligationV3() { }
    public static CheckedStringReceiptGate.Obligation obligation(CheckedStringBundleV1.DescribedEntry entry,
            String source, CheckedStringObligationV2.Context context) {
        if (source == null || !source.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("source digest");
        var old = CheckedStringObligationV2.obligation(entry,context);
        String frame = "atto.checked-string.obligation.v3\n"+source+"\n"+old.key()+"\n";
        try {
            String key=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(frame.getBytes(StandardCharsets.US_ASCII)));
            return new CheckedStringReceiptGate.Obligation(key,old.execute());
        } catch(NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }
    /** Requires a trusted quiescent directory, census, context and receipt list. */
    public static boolean completePublished(Path destination,List<CheckedStringBundleV1.DescribedEntry> census,
            String source,CheckedStringObligationV2.Context context,List<CheckedStringReceiptGate.Receipt> receipts) {
        if(destination==null || census==null || context==null || receipts==null || census.size()>CheckedStringBundleV1.MAX_ITEMS
                || receipts.size()!=census.size() || source==null || !source.matches("[0-9a-f]{64}")) return false;
        try {
            var snapshot=List.copyOf(census);
            var expected=new java.util.ArrayList<CheckedStringReceiptGate.Obligation>();
            var ids=new java.util.HashSet<String>();long total=0;
            for(var entry:snapshot) {
                if(!ids.add(entry.entry().literal()) || (total+=entry.entry().payload().length+entry.metadata().length)>CheckedStringBundleV1.MAX_BYTES) return false;
                expected.add(obligation(entry,source,context));
            }
            return CheckedStringReceiptGate.complete(expected,receipts) && CheckedStringBundleV1.matchesSourceBound(destination,snapshot,source);
        } catch(IllegalArgumentException | NullPointerException e) {return false;}
    }
}

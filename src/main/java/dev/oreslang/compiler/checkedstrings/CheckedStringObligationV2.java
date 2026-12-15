package dev.oreslang.compiler.checkedstrings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** Bind trusted checked census entries to a separately selected verification context. */
public final class CheckedStringObligationV2 {
    private CheckedStringObligationV2() { }
    public enum Level { PARSE, PREPARE, PLAN, EXECUTE }
    public record Context(String engine, String engineVersion, String policy, Level level) {
        public Context {
            for (String d : new String[]{engine,engineVersion,policy})
                if (d == null || !d.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("context digest");
            if (level == null) throw new IllegalArgumentException("level");
        }
    }
    public static CheckedStringReceiptGate.Obligation obligation(CheckedStringBundleV1.DescribedEntry described, Context context) {
        var e=described.entry();
        String frame="atto.checked-string.obligation.v2\n"+String.join("\n",e.literal(),hash(e.payload()),hash(described.metadata()),e.schema(),e.options(),e.provider(),context.engine(),context.engineVersion(),context.policy(),context.level().name().toLowerCase(java.util.Locale.ROOT))+"\n";
        return new CheckedStringReceiptGate.Obligation(hash(frame.getBytes(StandardCharsets.US_ASCII)),context.level()==Level.EXECUTE);
    }
    public static boolean complete(List<CheckedStringBundleV1.DescribedEntry> census,Context context,List<CheckedStringReceiptGate.Receipt> receipts) {
        if (census==null || context==null || census.size()>CheckedStringBundleV1.MAX_ITEMS) return false;
        var ids=new java.util.HashSet<String>();
        var obligations=new java.util.ArrayList<CheckedStringReceiptGate.Obligation>();
        long total=0;
        for(var item:census) {
            if(item==null || !ids.add(item.entry().literal()) || (total+=item.entry().payload().length+item.metadata().length)>CheckedStringBundleV1.MAX_BYTES) return false;
            obligations.add(obligation(item,context));
        }
        return CheckedStringReceiptGate.complete(obligations,receipts);
    }
    /** Require both exact published bytes and complete trusted receipts for the same census.
     * Caller must keep the directory and receipt list quiescent during admission.
     */
    public static boolean completePublished(java.nio.file.Path destination,List<CheckedStringBundleV1.DescribedEntry> census,
                                            Context context,List<CheckedStringReceiptGate.Receipt> receipts) {
        if(destination==null || census==null || census.size()>CheckedStringBundleV1.MAX_ITEMS) return false;
        try {
            var snapshot=List.copyOf(census);
            return complete(snapshot,context,receipts) && CheckedStringBundleV1.matchesDescribed(destination,snapshot);
        } catch(IllegalArgumentException | NullPointerException e) {return false;}
    }
    private static String hash(byte[] bytes) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
}

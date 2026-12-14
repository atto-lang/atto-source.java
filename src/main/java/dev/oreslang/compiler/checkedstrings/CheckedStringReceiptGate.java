package dev.oreslang.compiler.checkedstrings;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Exact inventory comparison of already trusted receipts; not attestation. */
public final class CheckedStringReceiptGate {
    private CheckedStringReceiptGate() { }
    public record Obligation(String key, boolean execute) { }
    public record Receipt(String key, String status, Boolean originalExecuted) { }
    private static boolean key(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
    public static boolean complete(List<Obligation> expected, List<Receipt> receipts) {
        if (expected == null || receipts == null || expected.size() > 4096 || expected.size() != receipts.size()) return false;
        Map<String,Boolean> remaining = new HashMap<>();
        for (Obligation item : expected) {
            if (item == null || !key(item.key()) || remaining.putIfAbsent(item.key(),item.execute()) != null) return false;
        }
        for (Receipt item : receipts) {
            if (item == null || !key(item.key()) || !"passed".equals(item.status())) return false;
            Boolean required = remaining.remove(item.key());
            if (required == null || !required.equals(item.originalExecuted())) return false;
        }
        return remaining.isEmpty();
    }
}

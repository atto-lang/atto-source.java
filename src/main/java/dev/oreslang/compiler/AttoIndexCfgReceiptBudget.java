package dev.oreslang.compiler;

/** Transport preflight for the compact CFG JSON serializer, not path admission. */
final class AttoIndexCfgReceiptBudget {
    static final int LIMIT = 1_048_576;
    private AttoIndexCfgReceiptBudget() {}

    // Exact quoted UTF-8 cost for canonical valid keys (no controls or backslash).
    // Reject malformed UTF-16; the caller separately checks canonical path grammar.
    static boolean fits(String unit) { return fits(unit, LIMIT); }
    static boolean fits(String unit, int limit) {
        if (unit == null || limit < 2 || unit.length() > limit - 2) return false;
        int remaining = limit - 2;
        for (int i = 0; i < unit.length();) {
            int cp = unit.codePointAt(i);
            if (cp >= 0xd800 && cp <= 0xdfff) return false;
            int cost = cp == '"' ? 2 : cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (cost > remaining) return false;
            remaining -= cost;
            i += Character.charCount(cp);
        }
        return true;
    }
}

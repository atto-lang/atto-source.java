package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;

public final class AttoIndexCfgReceiptBudgetOracle {
    private static void require(boolean yes) {
        if (!yes) throw new AssertionError("receipt byte-cost disagreement");
    }
    private static int bytes(String s) {
        return ("\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"").getBytes(StandardCharsets.UTF_8).length;
    }
    public static void main(String[] args) {
        long scalars = 0, comparisons = 0, mutant = 0;
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            if (cp >= 0xd800 && cp <= 0xdfff || Character.isISOControl(cp) || cp == ':' || cp == '\\') continue;
            String unit = "a" + Character.toString(cp) + "b";
            int n = bytes(unit);
            for (int limit = n - 1; limit <= n + 1; limit++) {
                boolean expected = n <= limit;
                require(AttoIndexCfgReceiptBudget.fits(unit, limit) == expected);
                if ((unit.getBytes(StandardCharsets.UTF_8).length + 2 <= limit) != expected) mutant++;
                comparisons++;
            }
            scalars++;
        }
        int max = AttoIndexCfgReceiptBudget.LIMIT;
        String[] exact = {"x".repeat(max - 2), "é".repeat((max - 2) / 2), "\"".repeat((max - 2) / 2)};
        for (String key : exact) {
            require(bytes(key) == max && AttoIndexCfgReceiptBudget.fits(key));
            require(!AttoIndexCfgReceiptBudget.fits(key + "x"));
        }
        require(!AttoIndexCfgReceiptBudget.fits("\ud800"));
        require(!AttoIndexCfgReceiptBudget.fits("\udc00"));
        require(!AttoIndexCfgReceiptBudget.fits(null));
        require(!AttoIndexCfgReceiptBudget.fits("x", 1));
        require(scalars == 1_111_997 && comparisons == scalars * 3 && mutant == 1);
        System.out.printf("JAVA_CFG_KEY_ORACLE_PASS scalars=%d comparisons=%d raw_only_mutant=%d boundary=10%n", scalars, comparisons, mutant);
    }
}

// Standalone host VC producer. Inputs are candidate facts, not trusted compiler facts.
public final class CbcAffineWithdrawV1 {
    private static final String TEMPLATE = "{\"vc\":{\"version\":1,\"theory\":\"affine-int-ge0\",\"id\":\"CBC.withdraw.@ID@\",\"variables\":[\"b\",\"a\"],\"assumptions\":[[\"0\",\"1\",\"0\"],[\"0\",\"0\",\"1\"],[\"@MAX@\",\"-1\",\"0\"],[\"@MAX@\",\"0\",\"-1\"]@REL@],\"goal\":@GOAL@},\"evidence\":@EVIDENCE@}";
    static String emit(long max, boolean relation, boolean upper) {
        if (max < 0) throw new IllegalArgumentException("negative bound");
        String evidence = upper ? (relation ? "{\"kind\":\"combination\",\"witness\":[\"0\",\"0\"],\"weights\":[\"0\",\"1\",\"1\",\"0\",\"0\"]}" : "{\"kind\":\"combination\",\"witness\":[\"0\",\"0\"],\"weights\":[\"0\",\"1\",\"1\",\"0\"]}")
            : (relation ? "{\"kind\":\"combination\",\"witness\":[\"0\",\"0\"],\"weights\":[\"0\",\"0\",\"0\",\"0\",\"1\"]}" : max == 0 ? "{\"kind\":\"combination\",\"witness\":[\"0\",\"0\"],\"weights\":[\"1\",\"0\",\"0\",\"1\"]}" : "{\"kind\":\"counterexample\",\"point\":[\"0\",\"1\"]}");
        return TEMPLATE.replace("@ID@", upper ? "upper" : "lower")
            .replace("@REL@", relation ? ",[\"0\",\"1\",\"-1\"]" : "")
            .replace("@GOAL@", upper ? "[\"@MAX@\",\"-1\",\"1\"]" : "[\"0\",\"1\",\"-1\"]")
            .replace("@MAX@", Long.toString(max)).replace("@EVIDENCE@", evidence);
    }
    public static void main(String[] args) {
        for (long bound : new long[]{Long.MAX_VALUE, 0, 7}) {
            for (boolean relation : new boolean[]{false,true}) {
                System.out.println(emit(bound,relation,false));
                System.out.println(emit(bound,relation,true));
            }
        }
    }
}

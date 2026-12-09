package dev.oreslang.compiler;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Kind;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Node;

/** Partial issue-only annotation pilot. No claim, trap, discharge or recovery proof. */
final class ExceptionalObligationSidecarV1 {
    private ExceptionalObligationSidecarV1() {}
    record Bundle(String path, String obligations) {}

    static Bundle encode(String parentCalls, int module, int declaration,
            ExceptionalPathSidecarV1.Boundary boundary, String sourceDigest,
            List<Node> nodes, Map<Integer,String> hints) {
        nodes = List.copyOf(nodes);
        hints = Map.copyOf(hints);
        if (nodes.size() > 256 || !sourceDigest.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("E_ERROR_OBLIGATION_BUDGET");
        String path = ExceptionalPathSidecarV1.encode(parentCalls,module,declaration,boundary,nodes);
        int[] slots = new int[nodes.size()];
        Arrays.fill(slots,-1);
        int count = 0, edges = 0;
        StringBuilder out = new StringBuilder("atto-path-obligations-v1\t")
                .append(ExceptionalSiteSidecarV1.digest(path)).append("\tPARTIAL\n");
        // Source-bound constructor spelling candidate, deliberately not an
        // authenticated nominal type ID. Never used to authorize a claim.
        String nominal = ExceptionalSiteSidecarV1.digest("atto-java-unverified-constructor-v1\n"
                + sourceDigest + "\nError\n");
        for (int i=0;i<nodes.size();i++) {
            Node node=nodes.get(i);
            edges+=node.targets().size();
            if (edges>1024) throw new IllegalArgumentException("E_ERROR_OBLIGATION_BUDGET");
            if (node.kind()==Kind.THROW || node.kind()==Kind.RAISE || node.kind()==Kind.ERR) {
                if (count==4 || node.kind()==Kind.ERR || !"Error".equals(hints.get(i)))
                    throw new IllegalArgumentException("E_ERROR_OBLIGATION_ORIGIN_UNSUPPORTED");
                slots[i]=count++;
                out.append("O\t").append(slots[i]).append('\t').append(i).append('\t')
                        .append(node.kind().name()).append('\t').append(nominal).append('\n');
            } else if (hints.containsKey(i)) {
                throw new IllegalArgumentException("E_ERROR_OBLIGATION_HINT");
            }
        }
        if (hints.size()!=count) throw new IllegalArgumentException("E_ERROR_OBLIGATION_HINT");
        // Possible most-recent issue slot at each node. Bit zero means no
        // preceding issue. Never guess a transfer when incoming histories differ.
        int[] incoming=new int[nodes.size()];
        incoming[0]=1;
        var queue=new ArrayDeque<Integer>();
        queue.add(0);
        while(!queue.isEmpty()){
            int id=queue.removeFirst();
            int next=slots[id]<0?incoming[id]:1<<(slots[id]+1);
            for(int target:nodes.get(id).targets()){
                int merged=incoming[target]|next;
                if(merged!=incoming[target]){
                    incoming[target]=merged;
                    queue.addLast(target);
                }
            }
        }
        for(int i=0;i<nodes.size();i++){
            out.append("N\t").append(i).append('\t');
            switch(nodes.get(i).kind()){
                case STEP -> out.append("PASS");
                case THROW,RAISE,ERR -> out.append("ISSUE\t").append(slots[i]);
                case RETURN -> out.append("RETURN");
                case ERROR_RESPONSE -> out.append("RESPONSE");
                case PANIC -> out.append("PANIC");
                case CANCEL -> out.append("CANCEL");
                case GAP,PENDING -> out.append("GAP");
                case PROPAGATE -> {
                    int mask=incoming[i];
                    if(mask<=1 || (mask&(mask-1))!=0)
                        throw new IllegalArgumentException("E_ERROR_OBLIGATION_AMBIGUOUS_TRANSFER");
                    out.append("TRANSFER\t").append(Integer.numberOfTrailingZeros(mask)-1);
                }
            }
            out.append('\n');
        }
        out.append("Z\t").append(count).append('\t').append(nodes.size()).append('\n');
        if(out.length()>65536)throw new IllegalArgumentException("E_ERROR_OBLIGATION_BUDGET");
        return new Bundle(path,out.toString());
    }
}

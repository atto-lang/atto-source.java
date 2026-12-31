package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** Canonical partial path wire. Structural evidence only; no attestation. */
public final class ExceptionalPathSidecarV1 {
    private ExceptionalPathSidecarV1() {}
    public enum Boundary { CALLABLE, CLOSED }
    public enum Kind { STEP, THROW, RAISE, ERR, RETURN, ERROR_RESPONSE, PROPAGATE, PANIC, CANCEL, PENDING, GAP }
    public record Node(Kind kind, List<Integer> targets) {
        public Node { Objects.requireNonNull(kind); targets = List.copyOf(targets); }
    }
    public static String encode(String parentCalls, int module, int declaration,
            Boundary boundary, List<Node> nodes) {
        Objects.requireNonNull(parentCalls);
        Objects.requireNonNull(boundary);
        nodes = List.copyOf(nodes);
        if (module < 0 || module >= 4096 || declaration < 0 || declaration >= 4096
                || nodes.isEmpty() || nodes.size() > 4096
                || parentCalls.length() > 524288 || !StandardCharsets.US_ASCII.newEncoder().canEncode(parentCalls))
            throw new IllegalArgumentException("E_ERROR_PATH_BUDGET");
        StringBuilder out = new StringBuilder("atto-path-outcomes-v1\t")
                .append(ExceptionalSiteSidecarV1.digest(parentCalls)).append('\t')
                .append(module).append('\t').append(declaration).append('\t')
                .append(boundary.name()).append("\tPARTIAL\n");
        int edges = 0;
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get(i);
            boolean transition = switch (node.kind()) {
                case STEP, THROW, RAISE, ERR -> true;
                default -> false;
            };
            if (transition != !node.targets().isEmpty())
                throw new IllegalArgumentException("E_ERROR_PATH_TRANSITION");
            if (node.targets().size() > 32768 - edges)
                throw new IllegalArgumentException("E_ERROR_PATH_BUDGET");
            edges += node.targets().size();
            out.append("N\t").append(i).append('\t').append(node.kind().name());
            int prior = -1;
            for (int target : node.targets()) {
                if (target <= prior || target >= nodes.size())
                    throw new IllegalArgumentException("E_ERROR_PATH_ENDPOINT");
                out.append('\t').append(target);
                prior = target;
            }
            out.append('\n');
            if (out.length() > 524288) throw new IllegalArgumentException("E_ERROR_PATH_BUDGET");
        }
        out.append("Z\t").append(nodes.size()).append('\t').append(edges).append('\n');
        if (out.length() > 524288) throw new IllegalArgumentException("E_ERROR_PATH_BUDGET");
        return out.toString();
    }
}

package dev.oreslang.types;

import java.util.HashMap;
import java.util.Map;

/** Restricted direct parameter return replay; no drop, loan or emitted-code proof. */
public final class BorrowMirAffineReturnReplayV2 {
    private BorrowMirAffineReturnReplayV2() { }
    public record Result(int modeled, int unavailable, int copies, int moves) { }
    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalArgumentException("affine return replay: " + reason);
    }
    public static Result replay(BorrowMirAuditV1.Report report) {
        require(report != null && BorrowMirAuditV1.AFFINE_RETURN_VERSION.equals(report.version())
                && !report.completeSourceInventory() && !report.verifiedEmittedCode(), "profile");
        require(report.functions().size() <= 128, "function budget");
        int modeled = 0, unavailable = 0, copies = 0, moves = 0;
        long functionId = 0;
        for (var trace : report.functions()) {
            require(trace.functionId() == ++functionId && trace.name() != null
                    && !trace.name().isBlank() && !trace.reason().isBlank(), "function identity");
            if (BorrowMirAuditV1.UNSUPPORTED.equals(trace.status())) {
                require(trace.instructions().isEmpty(), "unavailable events");
                unavailable++;
                continue;
            }
            require(BorrowMirAuditV1.MODEL_ONLY.equals(trace.status()) && trace.instructions().size() <= 66, "profile budget");
            Map<Integer, Boolean> roots = new HashMap<>();
            boolean selected = false, returned = false;
            long ordinal = 0;
            for (var e : trace.instructions()) {
                require(!returned && e.instructionId() == ++ordinal && e.compilerLocalEventOrdinal() == ordinal && !e.isSend(), "ordinal or Send");
                switch (e.operation()) {
                    case "INIT" -> {
                        require(!selected && e.ownerId() == roots.size() + 1 && e.ownerId() <= 64, "root inventory");
                        roots.put(e.ownerId(), e.isCopy());
                    }
                    case "READ", "MOVE_RETURN" -> {
                        boolean copy = e.operation().equals("READ");
                        require(!selected && roots.containsKey(e.ownerId()) && roots.get(e.ownerId()) == copy && e.isCopy() == copy, "return root kind");
                        selected = true;
                        if (copy) copies++; else { roots.remove(e.ownerId()); moves++; }
                    }
                    case "RETURN" -> {
                        require(selected && e.ownerId() == 0 && !e.isCopy(), "terminal return");
                        returned = true;
                    }
                    default -> throw new IllegalArgumentException("affine return replay: unsupported event");
                }
            }
            require(returned, "missing return");
            modeled++;
        }
        return new Result(modeled, unavailable, copies, moves);
    }
}

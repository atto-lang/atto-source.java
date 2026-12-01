package dev.oreslang.types;

import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.types.BorrowMirAuditV1.*;

public final class BorrowMirAffineReturnReplayV2Smoke {
    static Instruction e(int id, String op, int root, boolean copy) { return new Instruction(id, id, op, root, copy, false); }
    static Report report(List<Instruction> events) {
        return new Report(AFFINE_RETURN_VERSION, false, false, List.of(new FunctionTrace("echo", 1, MODEL_ONLY, "restricted", events)));
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        int accepted = 0, rejected = 0;
        for (int n = 1; n <= 8; n++) for (int mask = 0; mask < (1 << n); mask++) for (int root = 1; root <= n; root++) {
            var events = new ArrayList<Instruction>();
            for (int i = 1; i <= n; i++) events.add(e(i, "INIT", i, (mask & (1 << (i - 1))) != 0));
            boolean copy = (mask & (1 << (root - 1))) != 0;
            events.add(e(n + 1, copy ? "READ" : "MOVE_RETURN", root, copy));
            events.add(e(n + 2, "RETURN", 0, false));
            var result = BorrowMirAffineReturnReplayV2.replay(report(events));
            check(result.equals(new BorrowMirAffineReturnReplayV2.Result(1, 0, copy ? 1 : 0, copy ? 0 : 1)));
            accepted++;
            events.set(n, e(n + 1, copy ? "MOVE_RETURN" : "READ", root, !copy));
            try { BorrowMirAffineReturnReplayV2.replay(report(events)); throw new AssertionError("wrong kind accepted"); }
            catch (IllegalArgumentException expected) { rejected++; }
        }
        check(accepted == 3586 && rejected == 3586);
        System.out.println("AFFINE_RETURN_V2_PASS accepted=" + accepted + " rejected=" + rejected + " MODEL_ONLY");
    }
}

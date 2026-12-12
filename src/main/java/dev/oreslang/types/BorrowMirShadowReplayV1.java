package dev.oreslang.types;

import java.util.HashSet;
import java.util.Set;

/** Independent replay of the restricted Java shadow profile, not canonical MIR certification. */
public final class BorrowMirShadowReplayV1 {
    private BorrowMirShadowReplayV1() { }

    public record Result(int modeled, int unavailable, int events) { }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException("shadow replay: " + reason);
    }

    public static Result replay(BorrowMirAuditV1.Report report) {
        require(report != null && BorrowMirAuditV1.CONTRACT_VERSION.equals(report.version())
                && !report.completeSourceInventory() && !report.verifiedEmittedCode(), "profile");
        require(report.functions().size() <= 128, "function budget");
        int modeled = 0, unavailable = 0, events = 0;
        long functionId = 0;
        for (var trace : report.functions()) {
            require(trace.functionId() == ++functionId && trace.name() != null
                    && !trace.name().isBlank() && !trace.reason().isBlank(), "function identity");
            var instructions = trace.instructions();
            if (BorrowMirAuditV1.UNSUPPORTED.equals(trace.status())) {
                require(instructions.isEmpty(), "unsupported trace contains events");
                unavailable++;
                continue;
            }
            require(BorrowMirAuditV1.MODEL_ONLY.equals(trace.status())
                    && !instructions.isEmpty() && instructions.size() <= 1024, "trace profile");
            Set<Integer> owners = new HashSet<>();
            boolean reading = false, returned = false;
            long ordinal = 0;
            for (var event : instructions) {
                require(!returned && event.instructionId() == ++ordinal
                        && event.compilerLocalEventOrdinal() == ordinal && !event.isSend(), "event identity or order");
                switch (event.operation()) {
                    case "INIT" -> require(!reading && event.isCopy() && event.ownerId() == owners.size() + 1
                            && event.ownerId() <= 64 && owners.add(event.ownerId()), "Copy root initialization");
                    case "READ" -> {
                        require(!reading && event.isCopy() && owners.contains(event.ownerId()), "tracked Copy parameter read");
                        reading = true;
                    }
                    case "RETURN" -> {
                        require(reading && event.ownerId() == 0 && !event.isCopy(), "terminal return");
                        returned = true;
                    }
                    default -> throw new IllegalArgumentException("shadow replay: unsupported event");
                }
            }
            require(returned, "missing return");
            modeled++;
            events += instructions.size();
        }
        return new Result(modeled, unavailable, events);
    }
}

package dev.oreslang.compiler;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import static dev.oreslang.compiler.SourceIdentityV1.Domain.*;

/** Exhaustive bounded comparison against an independent abstract inventory. */
public final class SourceIdentityRegistryModelCheck {
    private static final String P = "pkg", R = "routine";
    private static final UUID A = new UUID(0, 1), B = new UUID(0, 2), C = new UUID(0, 3);
    private static final byte[] PA = SourceIdentityV1.encode(TRACE_LABEL, P, R, "a");
    private static final byte[] PB = SourceIdentityV1.encode(NAMED, P, "b");
    private static final byte[] PC = SourceIdentityV1.encode(NAMED, P, "c");
    private static final byte[] PD = SourceIdentityV1.encode(NAMED, P, "d");
    private static final UUID[] IDS = {A, A, B, B, C, null};
    private static final String[] TOKENS = {"a/site1", "a/site2", "b", "c", "d", null};
    private static UUID synthetic(byte[] preimage) {
        if (Arrays.equals(preimage, PA)) return A;
        if (Arrays.equals(preimage, PB) || Arrays.equals(preimage, PC)) return B;
        if (Arrays.equals(preimage, PD)) return C;
        throw new AssertionError("unexpected preimage");
    }
    private static UUID apply(SourceIdentityRegistry registry, int operation) {
        return switch (operation) {
            case 0 -> registry.register(TRACE_LABEL, P, "site1", R, "a");
            case 1 -> registry.register(TRACE_LABEL, P, "site2", R, "a");
            case 2 -> registry.register(NAMED, P, null, "b");
            case 3 -> registry.register(NAMED, P, null, "c");
            case 4 -> registry.register(NAMED, P, null, "d");
            case 5 -> registry.register(TRACE_LABEL, P, null, R, "a");
            default -> throw new AssertionError();
        };
    }
    private static void check(boolean condition) { if (!condition) throw new AssertionError(); }
    public static void main(String[] args) {
        int accepted = 0, rejected = 0, histories = 1;
        for (int i = 0; i < 5; i++) histories *= IDS.length;
        for (int history = 0; history < histories; history++) {
            var actual = new SourceIdentityRegistry(2, 4096, SourceIdentityRegistryModelCheck::synthetic);
            Map<UUID, String> model = new HashMap<>();
            int remaining = history;
            for (int step = 0; step < 5; step++) {
                int op = remaining % IDS.length;
                remaining /= IDS.length;
                UUID expectedId = IDS[op];
                String token = TOKENS[op];
                boolean allowed = expectedId != null && (model.containsKey(expectedId)
                        ? model.get(expectedId).equals(token) : model.size() < 2);
                int before = actual.size(); long bytes = actual.retainedPayloadBytes();
                try {
                    UUID id = apply(actual, op);
                    check(allowed && id.equals(expectedId));
                    if (model.containsKey(id)) check(actual.size() == before && actual.retainedPayloadBytes() == bytes);
                    model.put(id, token);
                    accepted++;
                } catch (IllegalArgumentException expected) {
                    check(!allowed && actual.size() == before && actual.retainedPayloadBytes() == bytes);
                    rejected++;
                }
                check(actual.size() == model.size() && actual.size() <= 2 && actual.retainedPayloadBytes() <= 4096);
            }
        }
        check(accepted + rejected == histories * 5);
        System.out.printf("%d histories, %d transitions: %d accepted, %d rejected; model agreement and rejection atomicity passed%n",
                histories, accepted + rejected, accepted, rejected);
    }
}

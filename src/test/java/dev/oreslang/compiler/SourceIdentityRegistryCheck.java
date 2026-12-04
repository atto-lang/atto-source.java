package dev.oreslang.compiler;

import java.util.UUID;
import static dev.oreslang.compiler.SourceIdentityV1.Domain.*;

/** Host inventory verification; forced collisions are synthetic. */
public final class SourceIdentityRegistryCheck {
    private static final String P = "org.example/payments", R = "payments::process(int)";
    private static final UUID FIXED = UUID.fromString("00112233-4455-8677-8899-aabbccddeeff");
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    private static void reject(SourceIdentityRegistry reg, Runnable action, String expected) {
        int n = reg.size(); long b = reg.retainedPayloadBytes();
        try { action.run(); } catch (IllegalArgumentException e) {
            check(e.getMessage().contains(expected));
            check(reg.size() == n && reg.retainedPayloadBytes() == b); return;
        }
        throw new AssertionError("invalid registration succeeded");
    }
    public static void main(String[] args) {
        var inventory = new SourceIdentityRegistry(4096, 1L << 22);
        int cases = 0;
        for (int i = 0; i < 1024; i++) {
            String label = "failure-" + i, site = "site-" + i;
            UUID id = inventory.register(TRACE_LABEL, P, site, R, label);
            check(id.equals(SourceIdentityV1.generate(TRACE_LABEL, P, R, label)));
            int size = inventory.size(); long bytes = inventory.retainedPayloadBytes();
            check(inventory.register(TRACE_LABEL, P, site, R, label).equals(id));
            check(inventory.size() == size && inventory.retainedPayloadBytes() == bytes);
            reject(inventory, () -> inventory.register(TRACE_LABEL, P, site + "-different", R, label), "duplicate");
            check(inventory.register(TRACE_LABEL, P, site, R, label).equals(id));
            cases++;
        }
        check(inventory.size() == 1024);
        var colliding = new SourceIdentityRegistry(4, 1024, ignored -> FIXED);
        check(colliding.register(NAMED, P, null, "a").equals(FIXED));
        reject(colliding, () -> colliding.register(NAMED, P, null, "b"), "collision");
        reject(colliding, () -> colliding.register(FILE, P, null, "a"), "collision");
        check(colliding.register(NAMED, P, null, "a").equals(FIXED));
        var capped = new SourceIdentityRegistry(1, 1024);
        check(capped.register(NAMED, P, null, "payment-service").toString().equals("9fd6bb63-2df4-8bfb-b422-f118b04c466d"));
        reject(capped, () -> capped.register(NAMED, P, null, "next"), "budget");
        check(capped.register(NAMED, P, null, "payment-service").toString().equals("9fd6bb63-2df4-8bfb-b422-f118b04c466d"));
        var bytes = new SourceIdentityRegistry(10, 1);
        reject(bytes, () -> bytes.register(NAMED, P, null, "a"), "budget");
        reject(inventory, () -> inventory.register(TRACE_LABEL, P, null, R, "bad"), "declaration");
        reject(inventory, () -> inventory.register(NAMED, P, "unexpected-site", "bad"), "declaration");
        reject(inventory, () -> inventory.register(FILE, P, null, "/abs"), "field");
        System.out.printf("%d labeled entries: replay, duplicate rejection and state preservation; 7 further rejection controls passed%n", cases);
    }
}

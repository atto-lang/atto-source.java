package dev.oreslang.types;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Exhaustive independent finite reference for diagnostic, not binding authority. */
public final class ReceiverNamespaceGateSmoke {
    public static void main(String[] args) {
        String[] namespaces = {"alpha", "beta", "gamma"};
        String[] types = {"Worker", "Other"};
        int checks = 0;
        for (int mask = 0; mask < 64; mask++) {
            Map<String, Set<String>> index = new HashMap<>();
            for (int n = 2; n >= 0; n--) for (int t = 0; t < 2; t++) {
                if ((mask & (1 << (n * 2 + t))) != 0) {
                    index.computeIfAbsent(types[t], k -> new LinkedHashSet<>()).add(namespaces[n]);
                }
            }
            for (int n = 0; n < 3; n++) for (int t = 0; t < 2; t++) {
                boolean local = (mask & (1 << (n * 2 + t))) != 0;
                boolean any = (mask & (21 << t)) != 0;
                boolean rejected = false;
                try {
                    ReceiverNamespaceGate.requireLocalOwner(namespaces[n], types[t], "call", index);
                } catch (IllegalArgumentException e) {
                    rejected = true;
                    if (!e.getMessage().startsWith("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH:")) throw e;
                }
                if (rejected != (any && !local)) throw new AssertionError("mask=" + mask);
                checks++;
            }
        }
        try {
            ReceiverNamespaceGate.requireLocalOwner("local", "Worker", "call",
                    Map.of("Worker", new LinkedHashSet<>(java.util.List.of("z", "a"))));
            throw new AssertionError("foreign owner accepted");
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().endsWith("[a, z]")) throw expected;
            checks++;
        }
        // Old #1675 explicitly rejected malformed declaration identity. Preserve
        // current unknown-owner deferral and deterministic foreign diagnostics.
        for (int field = 0; field < 3; field++) {
            for (String malformed : new String[]{null, "", " \t"}) {
                String[] args3 = {"alpha", "Worker", "call"};
                args3[field] = malformed;
                try {
                    ReceiverNamespaceGate.requireLocalOwner(args3[0], args3[1], args3[2], new HashMap<>());
                    throw new AssertionError("malformed declaration accepted: field=" + field);
                } catch (IllegalArgumentException expected) {
                    if (!expected.getMessage().equals("invalid out-of-line receiver declaration")) throw expected;
                    checks++;
                }
            }
        }
        if (checks != 394) throw new AssertionError("incomplete");
        System.out.println("RECEIVER_NAMESPACE_DIAGNOSTIC_CHECKS=" + checks);
    }
}

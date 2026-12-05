package dev.oreslang.compiler;

import java.util.IdentityHashMap;

public final class DebugProgramBindingChecks {
    private static int checks;
    private static void yes(boolean condition) {
        if (!condition) throw new AssertionError("binding invariant " + checks);
        ++checks;
    }
    private static void reject(Runnable action) {
        try { action.run(); throw new AssertionError("expected rejection"); }
        catch (IllegalArgumentException expected) { ++checks; }
    }
    public static void main(String[] args) {
        String source = "pub fnc main() -> int { return expand! dbg(syntax expr 42); } // ?";
        String digest = DebugSourceGrant.sha256(source);
        String a = new String("same"), b = new String("same");
        var sites = new IdentityHashMap<String,Integer>();
        sites.put(a, 42); sites.put(b, 7);
        var binding = new DebugProgramBinding<>("main.atto", digest, sites);
        binding.verifySource("main.atto", source); ++checks;
        binding.verifySource("main.atto", new String(source)); ++checks;
        yes(binding.requireSite(a) == 42 && binding.requireSite(b) == 7);
        reject(() -> binding.requireSite(new String("same")));
        reject(() -> binding.requireSite(null));
        reject(() -> binding.verifySource("other.atto", source));
        reject(() -> binding.verifySource("main.atto", source + " "));
        // Java UTF-8 replaces malformed UTF-16 with '?'; reject before hashing.
        String malformed = source.substring(0, source.length()-1) + '\ud800';
        yes(DebugSourceGrant.sha256(malformed).equals(digest));
        reject(() -> binding.verifySource("main.atto", malformed));
        sites.clear(); sites.put(a, 0);
        yes(binding.requireSite(a) == 42 && binding.requireSite(b) == 7);
        reject(() -> new DebugProgramBinding<>("main.atto", digest, new IdentityHashMap<>()));
        var large = new IdentityHashMap<Object,Integer>();
        for (int i=0;i<33;i++) large.put(new Object(), i);
        reject(() -> new DebugProgramBinding<>("main.atto", digest, large));
        System.out.println("DebugProgramBinding: " + checks + " checks passed (host only)");
    }
}

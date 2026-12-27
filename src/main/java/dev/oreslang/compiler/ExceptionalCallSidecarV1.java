package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.HashMap;
import java.util.Objects;

/** Selected declaration links only; never escaping effects or proof authority. */
public final class ExceptionalCallSidecarV1 {
    private ExceptionalCallSidecarV1() {}
    public static final String SCHEMA = "atto-error-calls-v1";
    public enum Boundary { DIRECT, TRAP }
    public record Decl(int module, int declaration) {}
    public record Link(Decl caller, int node, Decl target, Boundary boundary) {
        public Link { Objects.requireNonNull(caller); Objects.requireNonNull(target); Objects.requireNonNull(boundary); }
    }
    public record Bundle(String sites, String calls) {}

    public static Bundle encode(String unit, String sourceHash, ExceptionalSiteSidecarV1.Profile profile,
            List<ExceptionalSiteSidecarV1.Function> functions, List<Link> links) {
        if (links.size() > 4096) throw new IllegalArgumentException("call budget");
        functions = List.copyOf(functions);
        links = List.copyOf(links);
        String sites = ExceptionalSiteSidecarV1.encode(unit, sourceHash, profile, functions);
        var declarations = new HashMap<Decl, ExceptionalSiteSidecarV1.Function>();
        for (var f : functions) declarations.put(new Decl(f.module(), f.declaration()), f);
        StringBuilder out = new StringBuilder(SCHEMA).append('\t').append(sha(sites)).append("\tPARTIAL\n");
        long previous = -1;
        for (Link link : links) {
            var caller = declarations.get(link.caller());
            if (caller == null || !declarations.containsKey(link.target()) || link.node() < 0
                    || link.node() >= caller.nodes().size()) throw new IllegalArgumentException("unknown call endpoint");
            var kind = caller.nodes().get(link.node()).kind();
            var expected = link.boundary() == Boundary.DIRECT
                    ? ExceptionalSiteSkeletonV1.Kind.CALL_GAP : ExceptionalSiteSkeletonV1.Kind.TRAP_GAP;
            if (kind != expected) throw new IllegalArgumentException("call boundary mismatch");
            long key = ((long) caller.module() << 24) | ((long) caller.declaration() << 12) | link.node();
            if (key <= previous) throw new IllegalArgumentException("duplicate or unordered call site");
            previous = key;
            out.append("C\t").append(caller.module()).append('\t').append(caller.declaration()).append('\t')
                    .append(link.node()).append('\t').append(link.target().module()).append('\t')
                    .append(link.target().declaration()).append('\t').append(link.boundary().name()).append('\n');
        }
        return new Bundle(sites, out.append("Z\t").append(links.size()).append('\n').toString());
    }
    private static String sha(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}

package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Canonical bounded partial lexical inventory wire; never a proof receipt. */
public final class ExceptionalSiteSidecarV1 {
    private ExceptionalSiteSidecarV1() {}
    public static final String SCHEMA = "atto-error-sites-v1";
    public enum Profile { STRICT, COMPATIBILITY }
    public record Function(int module, int declaration, int arity, String name,
                           List<ExceptionalSiteSkeletonV1.Node> nodes) {
        public Function { nodes = List.copyOf(nodes); }
    }
    public static boolean validUnit(String unit) {
        if (unit == null || unit.length() > 512 || !unit.matches("[A-Za-z0-9_./-]+")) return false;
        for (String segment : unit.split("/", -1))
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
        return true;
    }
    static boolean validName(String name) {
        return name != null && name.matches("[A-Za-z_][A-Za-z0-9_]{0,255}");
    }
    public static String digest(String source) {
        Objects.requireNonNull(source);
        if (source.length() > 262144 || source.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff))
            throw new IllegalArgumentException("invalid source bytes");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(source.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    /** Structural serialization only. The trusted source entry point is separate. */
    public static String encode(String unit, String sourceHash, Profile profile, List<Function> input) {
        if (!validUnit(unit) || sourceHash == null || !sourceHash.matches("[0-9a-f]{64}") || profile == null)
            throw new IllegalArgumentException("invalid header");
        if (input.size() > 4096) throw new IllegalArgumentException("function budget");
        List<Function> functions = List.copyOf(input);
        StringBuilder out = new StringBuilder(SCHEMA).append('\t').append(unit).append('\t')
                .append(sourceHash).append('\t').append(profile.name()).append("\tPARTIAL\n");
        int total = 0, prevModule = -1, prevDecl = -1;
        for (Function f : functions) {
            if (f.module() < 0 || f.module() >= 4096 || f.declaration() < 0 || f.declaration() >= 4096
                    || f.arity() < 0 || f.arity() > 4096 || !validName(f.name())
                    || f.module() < prevModule || (f.module() == prevModule && f.declaration() <= prevDecl))
                throw new IllegalArgumentException("invalid or repeated function identity");
            prevModule = f.module(); prevDecl = f.declaration();
            if (f.nodes().size() > ExceptionalSiteSkeletonV1.MAX_NODES - total)
                throw new IllegalArgumentException("unit node budget");
            total += f.nodes().size();
            ExceptionalSiteSkeletonV1.project(f.nodes());
            out.append("F\t").append(f.module()).append('\t').append(f.declaration()).append('\t')
                    .append(f.arity()).append('\t').append(HexFormat.of().formatHex(f.name().getBytes(StandardCharsets.UTF_8))).append('\n');
            for (var n : f.nodes()) out.append("N\t").append(n.parent()).append('\t').append(n.kind().name()).append('\n');
            out.append("E\n");
        }
        return out.append("Z\t").append(functions.size()).append('\t').append(total).append('\n').toString();
    }
}

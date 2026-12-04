package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.Objects;

/**
 * Candidate compiler-to-core projection, not a wire ABI or checked type token.
 * The existing scalar descriptor path refuses the chars metadata rather than
 * discarding it. Only this explicit projection consumes it.
 */
public record ZordeStringProjection(long minimum, long maximum, int policy) {
    public ZordeStringProjection {
        if (minimum < 0 || maximum < minimum || policy < 0 || policy > 3)
            throw new IllegalArgumentException("invalid string projection");
    }

    public static ZordeStringProjection from(Ast.TypeRef base, Ast.RefinementSpec spec) {
        Objects.requireNonNull(base);
        Objects.requireNonNull(spec);
        if ((!base.name().equals("string") && !base.name().equals("String"))
                || !base.arguments().isEmpty() || base.inferArguments()
                || spec.whereExpression() != null || spec.nominal())
            throw new IllegalArgumentException("unsupported string projection");
        if (spec.bounds().size() > 4096)
            throw new IllegalArgumentException("projection clause quota");
        var lengths = new ArrayList<Ast.RefinementBound>();
        int policy = 0;
        boolean seen = false;
        for (var bound : spec.bounds()) {
            if (bound.property().equals("chars")) {
                if (seen || !bound.comparator().equals("eq")
                        || bound.constant() < 0 || bound.constant() > 3)
                    throw new IllegalArgumentException("unsupported or duplicate character policy");
                seen = true;
                policy = (int) bound.constant();
            } else {
                // Never discard a hole, even one that is outside the interval.
                if (!bound.property().equals("length") || bound.comparator().equals("ne"))
                    throw new IllegalArgumentException("unsupported projection predicate");
                lengths.add(bound);
            }
        }
        var interval = RefinementRules.normalize(base, lengths);
        if (!interval.excluded().isEmpty())
            throw new IllegalArgumentException("projection cannot encode exclusions");
        return new ZordeStringProjection(interval.min(), interval.max(), policy);
    }

    /**
     * Host candidate identity only. This domain is deliberately distinct from
     * oreslang.refinement.v1. It is not a serialized ABI or proof token.
     */
    public String candidateFingerprint() {
        String canonical = "atto.zorde.string-projection.candidate.v1\n"
                + "unicode-scalar\n" + minimum + "\n" + maximum + "\n" + policy;
        try {
            return java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                        .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** Host semantic predicate only; no resource budget or ownership proof. */
    public boolean accepts(Object raw) {
        if (!(raw instanceof String text)) return false;
        final long count;
        try {
            count = RefinementRules.unicodeScalarCount(text);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        if (count < minimum || count > maximum) return false;
        if (policy == 0) return true;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean upper = c >= 'A' && c <= 'Z';
            boolean lower = c >= 'a' && c <= 'z';
            if (!(policy == 1 ? upper || lower : policy == 2 ? upper : lower))
                return false;
        }
        return true;
    }

    /** Conservative structural entailment. Nominal types are not projected. */
    public boolean entails(ZordeStringProjection weaker) {
        Objects.requireNonNull(weaker);
        return minimum >= weaker.minimum && maximum <= weaker.maximum
                && (weaker.policy == 0 || policy == weaker.policy
                    || (weaker.policy == 1 && (policy == 2 || policy == 3)));
    }
}

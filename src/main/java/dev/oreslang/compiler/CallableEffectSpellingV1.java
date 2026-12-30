package dev.oreslang.compiler;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Candidate header normalization only: no effect allowance, typed failure bound,
 * capability, parser admission, or runtime certification is produced here. */
public final class CallableEffectSpellingV1 {
    private CallableEffectSpellingV1() {}
    public enum Atom {
        THROWS, RAISES, PANICS, SUSPENDS, BLOCKING, ALLOCATES, LOCKS,
        SPAWNS, SENDS, RECEIVES, NONDETERMINISTIC, UNSAFE
    }
    public enum Form { PREFIX, TRAILING, ANNOTATION }
    public record Spelling(Form form, String token) {
        public Spelling {
            Objects.requireNonNull(form);
            Objects.requireNonNull(token);
        }
    }
    public static Set<Atom> normalize(List<Spelling> supplied) {
        Objects.requireNonNull(supplied);
        if (supplied.size() > Atom.values().length)
            throw new IllegalArgumentException("E_EFFECT_HEADER: too many entries");
        EnumSet<Atom> result = EnumSet.noneOf(Atom.class);
        for (Spelling spelling : List.copyOf(supplied)) {
            Atom atom = decode(spelling);
            if (!result.add(atom))
                throw new IllegalArgumentException("E_EFFECT_HEADER: duplicate effect " + atom);
        }
        return Set.copyOf(result);
    }
    private static Atom decode(Spelling spelling) {
        String t = spelling.token();
        if (spelling.form() == Form.PREFIX) {
            return switch (t) {
                case "susp", "suspends", "⧖", "∂" -> Atom.SUSPENDS;
                default -> throw invalid();
            };
        }
        if (spelling.form() == Form.TRAILING) {
            return switch (t) {
                case "throws" -> Atom.THROWS;
                case "raises" -> Atom.RAISES;
                case "panics" -> Atom.PANICS;
                case "susp", "suspends" -> Atom.SUSPENDS;
                case "blocking" -> Atom.BLOCKING;
                case "allocates" -> Atom.ALLOCATES;
                case "locks" -> Atom.LOCKS;
                case "spawns" -> Atom.SPAWNS;
                case "sends" -> Atom.SENDS;
                case "receives" -> Atom.RECEIVES;
                case "nondeterministic" -> Atom.NONDETERMINISTIC;
                case "unsafe" -> Atom.UNSAFE;
                default -> throw invalid();
            };
        }
        return switch (t) {
            case "Throws" -> Atom.THROWS;
            case "Raises" -> Atom.RAISES;
            case "Panics" -> Atom.PANICS;
            case "Suspends" -> Atom.SUSPENDS;
            case "Blocking" -> Atom.BLOCKING;
            case "Allocates" -> Atom.ALLOCATES;
            case "Locks" -> Atom.LOCKS;
            case "Spawns" -> Atom.SPAWNS;
            case "Sends" -> Atom.SENDS;
            case "Receives" -> Atom.RECEIVES;
            case "Nondeterministic" -> Atom.NONDETERMINISTIC;
            case "Unsafe" -> Atom.UNSAFE;
            default -> throw invalid();
        };
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("E_EFFECT_HEADER: unknown or misplaced effect");
    }
}

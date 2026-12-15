package dev.oreslang.compiler;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import static dev.oreslang.compiler.CallableEffectSpellingV1.*;

/** Host-only exhaustive spelling equivalence, independent of the source parser. */
public final class CallableEffectSpellingV1Smoke {
    private static final String[] INLINE = {"throws", "raises", "panics", "suspends", "blocking",
        "allocates", "locks", "spawns", "sends", "receives", "nondeterministic", "unsafe"};
    private static final String[] ANNOT = {"Throws", "Raises", "Panics", "Suspends", "Blocking",
        "Allocates", "Locks", "Spawns", "Sends", "Receives", "Nondeterministic", "Unsafe"};
    private static void check(boolean b) { if (!b) throw new AssertionError(); }
    private static void rejected(List<Spelling> s) {
        try { normalize(s); } catch (IllegalArgumentException e) {
            check(e.getMessage().startsWith("E_EFFECT_HEADER:")); return;
        }
        throw new AssertionError("invalid spelling accepted");
    }
    public static void main(String[] args) {
        int rows = 0, duplicates = 0;
        for (int mask = 0; mask < 4096; mask++) {
            var a = new ArrayList<Spelling>(); var b = new ArrayList<Spelling>();
            var mixed = new ArrayList<Spelling>(); var expected = EnumSet.noneOf(Atom.class);
            for (int i = 0; i < INLINE.length; i++) if ((mask & (1 << i)) != 0) {
                expected.add(Atom.valueOf(INLINE[i].toUpperCase(java.util.Locale.ROOT)));
                a.add(new Spelling(Form.TRAILING, INLINE[i]));
                b.add(new Spelling(Form.ANNOTATION, ANNOT[i]));
                mixed.add(i == 3 ? new Spelling(Form.PREFIX, "susp") :
                    (i % 2 == 0 ? a.get(a.size()-1) : b.get(b.size()-1)));
            }
            check(normalize(a).equals(expected)); check(normalize(b).equals(expected));
            check(normalize(mixed).equals(expected)); rows += 3;
            for (int i = 0; i < INLINE.length; i++) if ((mask & (1 << i)) != 0) {
                var invalid = new ArrayList<>(a); invalid.add(new Spelling(Form.ANNOTATION, ANNOT[i]));
                rejected(invalid); duplicates++;
            }
        }
        for (String prefix : List.of("susp", "suspends", "⧖", "∂")) {
            check(normalize(List.of(new Spelling(Form.PREFIX,prefix))).equals(Set.of(Atom.SUSPENDS)));
            rejected(List.of(new Spelling(Form.PREFIX,prefix),new Spelling(Form.TRAILING,"susp")));
        }
        for (Spelling bad : List.of(new Spelling(Form.ANNOTATION,"suspends"),
                new Spelling(Form.TRAILING,"Suspends"),new Spelling(Form.PREFIX,"locks"),
                new Spelling(Form.ANNOTATION,"Unknown"),new Spelling(Form.TRAILING,"suspends "),
                new Spelling(Form.TRAILING,""),new Spelling(Form.ANNOTATION,"Throws(Error)")))
            rejected(List.of(bad));
        System.out.println("HOST_ONLY rows="+rows+" duplicate_controls="+duplicates+" prefix_aliases=4 invalid_controls=7");
    }
}

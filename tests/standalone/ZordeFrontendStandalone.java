package dev.oreslang;

import dev.oreslang.compiler.ZordeSchemaGenerator;
import dev.oreslang.types.ZordeStringProjection;
import java.util.List;

/** Standalone production frontend test: no JUnit, Truffle, Maven or dependency stubs. */
public final class ZordeFrontendStandalone {
    private static int checks;
    private static void check(boolean condition, String context) {
        if (!condition) throw new AssertionError(context);
        checks++;
    }
    private static void refuse(Runnable operation) {
        try {
            operation.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            checks++;
            return;
        }
        throw new AssertionError("expected refusal");
    }
    private static final String[] policies = {"any", "ascii_letters", "ascii_uppercase", "ascii_lowercase"};
    private static final String[] builders = {"anyCharacters", "asciiLetters", "asciiUppercase", "asciiLowercase"};
    private static boolean reference(String s, int lo, int hi, int p) {
        // Generated corpus contains only Unicode scalars. Malformed UTF-16 is tested separately.
        int count = s.codePointCount(0, s.length());
        if (count < lo || count > hi) return false;
        return switch (p) {
            case 0 -> true;
            case 1 -> s.matches("[A-Za-z]*");
            case 2 -> s.matches("[A-Z]*");
            case 3 -> s.matches("[a-z]*");
            default -> throw new AssertionError("bad reference policy");
        };
    }
    public static void main(String[] args) {
        var corpus = new java.util.ArrayList<String>();
        corpus.add("");
        var frontier = List.of("");
        for (int n = 1; n <= 3; n++) {
            var next = new java.util.ArrayList<String>();
            for (String prefix : frontier)
                for (String ch : List.of("A", "z", "0", "é", "😀", "\u0301"))
                    next.add(prefix + ch);
            corpus.addAll(next);
            frontier = next;
        }
        for (int lo = 0; lo <= 3; lo++) for (int hi = lo; hi <= 3; hi++) for (int p = 0; p < 4; p++) {
            String type = "namespace app; type X = string with min_length " + lo
                    + " and max_length " + hi + " and chars " + policies[p] + ";";
            String schema = "namespace app; const S = Zorde.string().minLength(" + lo
                    + ")." + builders[p] + "().maxLength(" + hi + "); type X = Zorde.infer<S>;";
            var a = ZordeSchemaGenerator.planSourceWithStringPolicies(type);
            var b = ZordeSchemaGenerator.planSourceWithStringPolicies(schema);
            var x = a.stringPolicy("app.X");
            check(x.equals(new ZordeStringProjection(lo, hi, p)), "projection shape");
            check(x.equals(b.stringPolicy("app.X")), "source form equivalence");
            check(x.candidateFingerprint().equals(b.stringPolicy("app.X").candidateFingerprint()), "fingerprint");
            for (String s : corpus) {
                boolean expected = reference(s, lo, hi, p);
                check(a.acceptsStringPolicyLiteral("app.X", s) == expected, "type-first literal");
                check(b.acceptsStringPolicyLiteral("app.X", s) == expected, "schema-first literal");
            }
            check(!x.accepts(String.valueOf((char)0xd800)), "isolated high surrogate");
            check(!x.accepts(String.valueOf((char)0xdc00)), "isolated low surrogate");
            check(!x.accepts(42L), "wrong type");
            refuse(a::schemas);
            refuse(() -> b.tryFrom("app.X", "A"));
            refuse(() -> ZordeSchemaGenerator.planSource(type));
            refuse(() -> ZordeSchemaGenerator.planSource(schema));
        }
        for (String suffix : List.of("chars han", "chars ascii_letters and length ne 2",
                "min_length -1", "chars ascii_letters and chars ascii_letters",
                "min_length 4 and max_length 3", "length > 9223372036854775807"))
            refuse(() -> ZordeSchemaGenerator.planSourceWithStringPolicies("type X = string with " + suffix + ";"));
        var old = ZordeSchemaGenerator.planSource("namespace app; type Port = int with value >= 1 and value <= 65535;");
        check(old.schema("app.Port").fingerprint().equals(
                "6162f74ca5d074640b2415eae37297ce299c6e1d1c77b6e9afb76ad686049cd2"), "legacy digest unchanged");
        System.out.println("ZORDE_FRONTEND_HOST_PASS checks=" + checks + " corpus=" + corpus.size()
                + " java=" + System.getProperty("java.version"));
    }
}

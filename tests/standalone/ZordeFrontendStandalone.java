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
    /** Same-plan checked values must retain the exact immutable payload.
     * Enumerate the complete bounded predicate relation against an independent
     * finite alphabet, including the vacuous empty-only domain.
     */
    private static void verifyEntailmentAndConstruction(List<String> corpus) {
        var source = new StringBuilder("namespace app; ");
        var descriptors = new java.util.ArrayList<ZordeStringProjection>();
        var names = new java.util.ArrayList<String>();
        for (int lo = 0; lo <= 3; lo++) for (int hi = lo; hi <= 3; hi++) for (int p = 0; p < 4; p++) {
            String name = "T" + descriptors.size();
            names.add("app." + name);
            descriptors.add(new ZordeStringProjection(lo, hi, p));
            source.append("type ").append(name).append(" = string with min_length ")
                .append(lo).append(" and max_length ").append(hi)
                .append(" and chars ").append(policies[p]).append("; ");
        }
        var plan = ZordeSchemaGenerator.planSourceWithStringPolicies(source.toString());
        var other = ZordeSchemaGenerator.planSourceWithStringPolicies(source.toString());
        int pairs = 0, witnesses = 0, widenings = 0, refusals = 0;
        for (int i = 0; i < names.size(); i++) {
            var from = plan.stringPolicy(names.get(i));
            check(from.equals(descriptors.get(i)), "source descriptor");
            check(from.candidateFingerprint().equals(other.stringPolicy(names.get(i)).candidateFingerprint()),
                    "same schema digest across separate plans");
            var values = new java.util.ArrayList<ZordeSchemaGenerator.CheckedString>();
            for (String s : corpus) {
                String raw = new String(s);
                var converted = plan.tryFromStringPolicy(names.get(i), raw);
                boolean expected = reference(raw, (int)from.minimum(), (int)from.maximum(), from.policy());
                check(converted.ok() == expected, "construction oracle");
                if (expected) {
                    check(converted.value().intoInner() == raw, "exact immutable payload");
                    check(converted.value().qualifiedTypeName().equals(names.get(i)), "source identity");
                    check(converted.value().candidateFingerprint().equals(from.candidateFingerprint()), "source digest");
                    refuse(converted::error);
                    values.add(converted.value());
                } else {
                    check(converted.error().code().equals("constraint_violation"), "failure code");
                    check(converted.error().schemaFingerprint().equals(from.candidateFingerprint()), "failure digest");
                    refuse(converted::value);
                }
            }
            for (int j = 0; j < names.size(); j++) {
                var to = plan.stringPolicy(names.get(j));
                boolean proof = from.entails(to);
                boolean counterexample = false;
                for (String s : corpus) {
                    boolean sourceAccepts = reference(s, (int)from.minimum(), (int)from.maximum(), from.policy());
                    boolean targetAccepts = reference(s, (int)to.minimum(), (int)to.maximum(), to.policy());
                    if (sourceAccepts && !targetAccepts) counterexample = true;
                    witnesses++;
                }
                check(!proof || !counterexample, "sound structural entailment");
                check(proof || counterexample || from.maximum() == 0, "unexpected conservative gap");
                for (var value : values) {
                    String target = names.get(j);
                    if (proof) {
                        var widened = plan.widenStringPolicy(value, target);
                        check(widened.intoInner() == value.intoInner(), "widening payload identity");
                        check(widened.qualifiedTypeName().equals(target), "widening target identity");
                        check(widened.candidateFingerprint().equals(to.candidateFingerprint()), "widening target digest");
                        widenings++;
                    } else {
                        refuse(() -> plan.widenStringPolicy(value, target));
                        refusals++;
                    }
                    refuse(() -> other.widenStringPolicy(value, target));
                }
                pairs++;
            }
        }
        check(pairs == 1600 && witnesses == 1600 * corpus.size(), "complete finite relation");
        System.out.println("ZORDE_HOST_ENTAILMENT pairs=" + pairs + " witnesses=" + witnesses
                + " widenings=" + widenings + " refused=" + refusals
                + " cross_plan_refusals=" + (widenings + refusals));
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
        // Pinned AttoSpec #465 corpus blob 4c4d1d22f24ed28b7206ca25731e1fef07d8c8da; actual production host predicate.
        check(new ZordeStringProjection(2, 3, 0).accepts("") == false, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("a") == false, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("ab") == true, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("hey") == true, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("four") == false, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("é😀") == true, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("😀😀😀") == true, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("🇵🇪") == true, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("é") == true, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("é") == false, "spec Z");
        check(new ZordeStringProjection(2, 3, 0).accepts("﻿a") == true, "spec Z");
        check(new ZordeStringProjection(3, 32, 0).accepts("ab") == false, "spec Username");
        check(new ZordeStringProjection(3, 32, 0).accepts("abc") == true, "spec Username");
        check(new ZordeStringProjection(3, 32, 0).accepts("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") == true, "spec Username");
        check(new ZordeStringProjection(3, 32, 0).accepts("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa") == false, "spec Username");
        check(new ZordeStringProjection(2, 20, 1).accepts("Az") == true, "spec ASCIIName");
        check(new ZordeStringProjection(2, 20, 1).accepts("A_") == false, "spec ASCIIName");
        check(new ZordeStringProjection(2, 20, 1).accepts("A1") == false, "spec ASCIIName");
        check(new ZordeStringProjection(2, 20, 1).accepts("Aé") == false, "spec ASCIIName");
        check(new ZordeStringProjection(2, 20, 1).accepts("Ａb") == false, "spec ASCIIName");
        check(new ZordeStringProjection(2, 20, 1).accepts("aaaaaaaaaaaaaaaaaaaa") == true, "spec ASCIIName");
        check(new ZordeStringProjection(2, 20, 1).accepts("aaaaaaaaaaaaaaaaaaaaa") == false, "spec ASCIIName");
        // Strict decoder boundary refuses malformed UTF-8 before the Java String predicate.
        // This checks JDK decoding, not the Atto guest scanner or an integrated wire adapter.
        for (byte[] malformed : new byte[][]{new byte[]{(byte)192,(byte)175}, new byte[]{(byte)237,(byte)160,(byte)128}, new byte[]{(byte)244,(byte)144,(byte)128,(byte)128}, new byte[]{(byte)240,(byte)159}, new byte[]{(byte)128}, new byte[]{(byte)255}}) {
            boolean rejected = false;
            try {
                java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(malformed));
            } catch (java.nio.charset.CharacterCodingException expected) {
                rejected = true;
            }
            check(rejected, "strict host decode");
        }
        verifyEntailmentAndConstruction(corpus);
        System.out.println("ZORDE_FRONTEND_HOST_PASS checks=" + checks + " corpus=" + corpus.size()
                + " java=" + System.getProperty("java.version"));
    }
}

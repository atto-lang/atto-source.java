package dev.oreslang.compiler;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * Facts v1 must match atto-source.rs key-for-key (position-free); the full
 * cross-compiler corpus lives in atto-lang/atto-index.rs tests/parity.
 */
class AttoIndexFactsV1Test {
    private static final String SRC = """
        fnc apply_discount(int value): int {
          if value > 100 {
            return value - 5;
          }
          return value;
        }

        fnc charge(int balance, int amount): int {
          if amount <= 0 {
            return 0;
          } elif balance < amount {
            return -1;
          } else {
            val x = apply_discount(amount);
            return x;
          }
        }
        """;

    @Test
    void emitsRsCompatibleKeysLineageAndGuards() {
        String out = AttoIndexFactsV1.emit(SRC, "src/pay.atto", "test");
        assertTrue(out.startsWith("{\"kind\":\"unit\",\"schema\":\"atto-index-facts-v1\""), out);
        assertTrue(out.contains("\"outcome\":\"accepted\""));
        assertTrue(out.contains("\"id\":\"charge/2#amount@0\""), "param binding key");
        assertTrue(out.contains("\"param_index\":1"), "param index");
        // exact call target and argument lineage into the callee's port
        assertTrue(out.contains("\"callee\":\"apply_discount/1\",\"call_kind\":\"call\",\"certainty\":\"EXACT\""), out);
        assertTrue(out.contains("\"dst\":\"apply_discount/1#param0\",\"src\":\"charge/2#amount@0\",\"rel\":\"PASSED_AS\""), out);
        assertTrue(out.contains("\"dst\":\"charge/2#x@0\",\"src\":\"apply_discount/1#return\",\"rel\":\"RETURNED_FROM\""), out);
        // else arm negates both earlier arms
        assertTrue(out.contains("\"form\":\"else\",\"arm\":2,\"line\":0,\"col\":0,\"text\":\"\",\"reads\":[],\"negates\":[\"charge/2/g0\",\"charge/2/g1\"]"), out);
        assertTrue(out.contains("\"coverage\":\"full\""));
        assertTrue(out.contains("\"id\":\"apply_discount/1/site/0\""), out);
        assertTrue(out.contains("\"id\":\"charge/2/site/0\""), out);
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (String line : out.lines().filter(l -> l.startsWith("{\"kind\":\"site\"")).toList()) {
            String key = line.substring(line.indexOf("\"id\":\"") + 6);
            key = key.substring(0, key.indexOf('"'));
            assertTrue(keys.add(key), "duplicate site " + key);
            assertTrue(key.matches(".+/site/[0-9]+"), key);
            assertTrue(line.contains("\"line\":0,\"col\":0"), "never invent source locations");
        }
        assertFalse(keys.isEmpty());
    }

    @Test
    void typedRuntimeConstHasImmutableBindingAndDerivedLineage() {
        String source = "fnc main(): int { val seed = 6; const scaled: int = seed * 7; return scaled; }";
        String out = AttoIndexFactsV1.emit(source, "src/local_chain.atto", "test");
        assertTrue(out.contains("\"outcome\":\"accepted\""), out);
        assertTrue(out.contains("\"coverage\":\"full\""), out);
        assertEquals(1L, out.lines().filter(line ->
            line.contains("\"kind\":\"binding\"")
            && line.contains("\"id\":\"main/0#scaled@0\"")
            && line.contains("\"mutable\":false")).count(), out);
        assertEquals(1L, out.lines().filter(line ->
            line.contains("\"kind\":\"flow\"")
            && line.contains("\"dst\":\"main/0#scaled@0\"")
            && line.contains("\"src\":\"main/0#seed@0\"")
            && line.contains("\"rel\":\"DERIVED_FROM\"")).count(), out);
    }

    @Test
    void rejectedProgramsEmitOnlyARejectedHeader() {
        String out = AttoIndexFactsV1.emit("fnc main(): int {\n  return missing_name;\n}\n", "src/bad.atto", "test");
        assertTrue(out.contains("\"outcome\":\"rejected\""), out);
        assertEquals(1, out.lines().count(), "no facts are guessed for a rejected unit");
    }

    @Test
    void nonScalarLocalDoesNotClaimFullCoverage() {
        String out = AttoIndexFactsV1.emit("fnc f(): int {\n  val s = \"hello\";\n  return 0;\n}\n", "src/string.atto", "test");
        if (out.contains("\"outcome\":\"accepted\"")) {
            assertTrue(out.contains("\"coverage\":\"partial\""), out);
            assertTrue(out.contains("non-scalar"), out);
        } else {
            assertTrue(out.contains("\"outcome\":\"rejected\""), out);
            assertEquals(1, out.lines().count(), out);
        }
    }

    @Test
    void unsupportedConstructsArePartialNotGuessed() {
        String out = AttoIndexFactsV1.emit("fnc f(int n): int {\n  var i = 0;\n  while i < n { set i <- i + 1; }\n  return i;\n}\n", "src/w.atto", "test");
        if (out.contains("\"outcome\":\"accepted\"")) {
            assertTrue(out.contains("\"coverage\":\"partial\""), out);
            assertTrue(out.contains("are not distinguished"), out);
        }
    }

    // Portable corpus independently authored for the LLVM declaration pilot.
    // The same bytes, digest and declaration expectations are used in Rust.
    @Test
    void portableScalarDeclarationProjection() {
        checkPortable("fnc choose(bool enabled, int first, int second): int {\n  if enabled {\n    return first;\n  }\n  return second;\n}\nfnc main(): int { return choose(true, 21, 42); }\n", "src/scalar_order.atto", "ecfc11313a22e6c23a2534de8a3eab295681968482455dd0f2f8b147b880030b",
            new String[][] {
                {"\"kind\":\"function\"", "\"id\":\"choose/3\"", "\"qname\":\"choose\"", "\"arity\":3", "\"owner\":\"top\"", "\"ret\":\"int\"", "\"suspends\":false"},
                {"\"kind\":\"function\"", "\"id\":\"main/0\"", "\"qname\":\"main\"", "\"arity\":0", "\"owner\":\"top\"", "\"ret\":\"int\"", "\"suspends\":false"},
                {"\"kind\":\"binding\"", "\"id\":\"choose/3#enabled@0\"", "\"fn\":\"choose/3\"", "\"name\":\"enabled\"", "\"type\":\"bool\"", "\"param_index\":0", "\"mutable\":false", "\"role\":\"param\""},
                {"\"kind\":\"binding\"", "\"id\":\"choose/3#first@0\"", "\"fn\":\"choose/3\"", "\"name\":\"first\"", "\"type\":\"int\"", "\"param_index\":1", "\"mutable\":false", "\"role\":\"param\""},
                {"\"kind\":\"binding\"", "\"id\":\"choose/3#second@0\"", "\"fn\":\"choose/3\"", "\"name\":\"second\"", "\"type\":\"int\"", "\"param_index\":2", "\"mutable\":false", "\"role\":\"param\""}
            });
        checkPortable("fnc increment(int input): int { return input + 1; }\nfnc twice(int input): int { return input + input; }\nfnc main(): int { return twice(increment(10)); }\n", "src/scalar_chain.atto", "0f1e58f6498709a43f27e086211ab9cf9290ea8b01ec2c7678326669c1472ea6",
            new String[][] {
                {"\"kind\":\"function\"", "\"id\":\"increment/1\"", "\"qname\":\"increment\"", "\"arity\":1", "\"owner\":\"top\"", "\"ret\":\"int\"", "\"suspends\":false"},
                {"\"kind\":\"function\"", "\"id\":\"twice/1\"", "\"qname\":\"twice\"", "\"arity\":1", "\"owner\":\"top\"", "\"ret\":\"int\"", "\"suspends\":false"},
                {"\"kind\":\"function\"", "\"id\":\"main/0\"", "\"qname\":\"main\"", "\"arity\":0", "\"owner\":\"top\"", "\"ret\":\"int\"", "\"suspends\":false"},
                {"\"kind\":\"binding\"", "\"id\":\"increment/1#input@0\"", "\"fn\":\"increment/1\"", "\"name\":\"input\"", "\"type\":\"int\"", "\"param_index\":0", "\"mutable\":false", "\"role\":\"param\""},
                {"\"kind\":\"binding\"", "\"id\":\"twice/1#input@0\"", "\"fn\":\"twice/1\"", "\"name\":\"input\"", "\"type\":\"int\"", "\"param_index\":0", "\"mutable\":false", "\"role\":\"param\""}
            });
    }

    @Test
    void quartetIntegerOrderProjection() {
        checkPortable("fnc choose(int first, int second): int { return first - second; }\nfnc main(): int { return choose(42, 21); }\n", "src/int_order.atto", "efc616bcd76ee5ea8699ccc0463f75adeac3da7d1a9fe5a960756031a945904f",
            new String[][] {
                {"\"kind\":\"function\"", "\"id\":\"choose/2\"", "\"qname\":\"choose\"", "\"arity\":2", "\"owner\":\"top\"", "\"ret\":\"int\"", "\"suspends\":false"},
                {"\"kind\":\"function\"", "\"id\":\"main/0\"", "\"qname\":\"main\"", "\"arity\":0", "\"owner\":\"top\"", "\"ret\":\"int\"", "\"suspends\":false"},
                {"\"kind\":\"binding\"", "\"id\":\"choose/2#first@0\"", "\"fn\":\"choose/2\"", "\"name\":\"first\"", "\"type\":\"int\"", "\"param_index\":0", "\"mutable\":false", "\"role\":\"param\""},
                {"\"kind\":\"binding\"", "\"id\":\"choose/2#second@0\"", "\"fn\":\"choose/2\"", "\"name\":\"second\"", "\"type\":\"int\"", "\"param_index\":1", "\"mutable\":false", "\"role\":\"param\""}
            });
    }

    private static void checkPortable(String source, String unit, String digest, String[][] expected) {
        String output = AttoIndexFactsV1.emit(source, unit, "portable-test");
        String header = output.lines().findFirst().orElseThrow();
        assertTrue(header.contains("\"source_sha256\":\"" + digest + "\""), header);
        assertTrue(header.contains("\"unit\":\"" + unit + "\""), header);
        assertTrue(header.contains("\"outcome\":\"accepted\""), header);
        var declarations = output.lines().filter(line ->
            line.contains("\"kind\":\"function\"") ||
            (line.contains("\"kind\":\"binding\"") && line.contains("\"role\":\"param\""))).toList();
        assertEquals(expected.length, declarations.size(), output);
        for (String[] fields : expected) {
            assertEquals(1L, declarations.stream().filter(line ->
                java.util.Arrays.stream(fields).allMatch(line::contains)).count(), output);
        }
    }
    @Test
    void portableNestedStatementIdentityAndGuardOrder() {
        String source = "fnc clamp(int lo, int hi, int v): int {\n  if v < lo {\n    return lo;\n  } elif v > hi {\n    if hi < 0 {\n      return 0;\n    }\n    return hi;\n  } else {\n    val inside = v;\n    return inside;\n  }\n}\n\nfnc main(): int {\n  val a = clamp(0, 10, 42);\n  return a;\n}\n";
        String output = AttoIndexFactsV1.emit(source, "src/nested.atto", "portable-site-test");
        assertTrue(output.lines().findFirst().orElseThrow().contains("\"source_sha256\":\"f9d145a590d15f56d4eb2fa150c3958b097a414b0453c99388b4671db4204d62\""), output);
        assertTrue(output.contains("\"outcome\":\"accepted\""), output);
        assertEquals(output, AttoIndexFactsV1.emit(source, "src/nested.atto", "portable-site-test"));
        var actual = output.lines().filter(line -> line.startsWith("{\"kind\":\"site\"")).toList();
        String[][] expected = {
            {"clamp/3/site/0", "null"},
            {"clamp/3/site/1", "\"clamp/3/g0\""},
            {"clamp/3/site/2", "\"clamp/3/g1\""},
            {"clamp/3/site/3", "\"clamp/3/g2\""},
            {"clamp/3/site/4", "\"clamp/3/g1\""},
            {"clamp/3/site/5", "\"clamp/3/g3\""},
            {"clamp/3/site/6", "\"clamp/3/g3\""},
            {"main/0/site/0", "null"},
            {"main/0/site/1", "null"}
        };
        assertEquals(expected.length, actual.size(), output);
        for (int i=0; i<expected.length; i++) {
            String key=expected[i][0], guard=expected[i][1];
            assertTrue(actual.get(i).contains("\"id\":\"" + key + "\""), actual.get(i));
            assertTrue(actual.get(i).contains("\"guard\":" + guard + "}"), actual.get(i));
            assertTrue(actual.get(i).contains("\"line\":0,\"col\":0"), "no fabricated source location");
        }
    }

    @Test
    void canonicalUnitIdentityAdmission() {
        for (String bad : java.util.List.of("", "/main.atto", "./main.atto", "a/../main.atto",
                "a//main.atto", "a\\main.atto", "a:b.atto", "a\u0085.atto")) {
            assertFalse(AttoIndexFactsV1.validUnitPath(bad), bad);
            assertThrows(IllegalArgumentException.class, () -> AttoIndexFactsV1.emit(SRC, bad, "test"));
        }
        assertTrue(AttoIndexFactsV1.validUnitPath("src/日本.atto"));
        assertFalse(AttoIndexFactsV1.validUnitPath(String.valueOf((char)0xd800)));
    }
    @Test
    void checkedEmissionOutcomeIsExplicit() {
        var accepted = AttoIndexFactsV1.emitResult(SRC, "src/日本.atto", "test");
        assertTrue(accepted.accepted());
        assertEquals(0, accepted.exitStatus());
        assertEquals(AttoIndexFactsV1.emit(SRC, "src/日本.atto", "test"), accepted.facts());
        String invalid = "fnc main(): int { return missing_name; }";
        var rejected = AttoIndexFactsV1.emitResult(invalid, "src/bad.atto", "test");
        assertFalse(rejected.accepted());
        assertEquals(1, rejected.exitStatus());
        assertEquals(1, rejected.facts().lines().count());
        assertTrue(rejected.facts().contains("\"outcome\":\"rejected\""));
    }
    @Test
    void exactSourceIdentityRejectsReplacementEncoding() {
        for (char surrogate : new char[]{0xd800,0xdbff,0xdc00,0xdfff}) {
            String bad = SRC + "//" + surrogate;
            assertThrows(IllegalArgumentException.class, () -> AttoIndexFactsV1.emitResult(bad, "src/main.atto", "test"));
        }
        assertTrue(AttoIndexFactsV1.exactUtf8Text("src/日本/😀"));
        assertThrows(IllegalArgumentException.class, () -> AttoIndexFactsV1.emitResult(SRC, "src/main.atto", " "));
        assertThrows(IllegalArgumentException.class, () -> AttoIndexFactsV1.emitResult(SRC, "src/main.atto", "bad\nversion"));
    }

    @Test
    void lfDelimitedLineCountIsPortable() {
        assertEquals(0, AttoIndexFactsV1.lfLineCount(""));
        assertEquals(1, AttoIndexFactsV1.lfLineCount("a\rb\r"));
        assertEquals(2, AttoIndexFactsV1.lfLineCount("a\r\nb\r\n"));
        assertEquals(2, AttoIndexFactsV1.lfLineCount("a\nb"));
        assertEquals(1, AttoIndexFactsV1.lfLineCount("a\u0085b\u2028c"));
        String source = "fnc main():int{\rreturn 42;\r}\r";
        String header = AttoIndexFactsV1.emit(source, "src/main.atto", "test").split("\n")[0];
        assertTrue(header.contains("\"lines\":1}"), header);
    }
    @Test
    void dependencyEvidenceBindsCheckedFactsAndRejectsUnsupportedGraph() {
        String code = "fnc helper(int x): int { return x + 1; } fnc main(): int { return helper(41); }";
        String unit = "src/日本.atto";
        String facts = AttoIndexFactsV1.emit(code,unit,"test");
        String bundle = AttoIndexFactsV1.emitDependencyEvidence(code,unit,"test");
        assertTrue(bundle.contains("\"schema\":\"atto-index-dependency-evidence-v1\""),bundle);
        assertTrue(bundle.contains("\"declarations\":[\"helper/1\",\"main/0\"]"),bundle);
        assertTrue(bundle.contains("\"direct_calls\":[[\"main/0\",\"helper/1\"]]"),bundle);
        assertTrue(bundle.contains("\"dependency_complete\":false"),bundle);
        try {
            String digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(facts.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            assertTrue(bundle.contains("\"facts_sha256\":\""+digest+"\""),bundle);
        } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
        assertThrows(IllegalArgumentException.class,()->AttoIndexFactsV1.emitDependencyEvidence(
            "fnc main(): int { return missing_name; }",unit,"test"));
    }

}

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
        String out = AttoIndexFactsV1.emit("fnc f(int n): int {\n  var i = 0;\n  while i < n { i = i + 1; }\n  return i;\n}\n", "src/w.atto", "test");
        if (out.contains("\"outcome\":\"accepted\"")) {
            assertTrue(out.contains("\"coverage\":\"partial\""), out);
            assertTrue(out.contains("is not indexed"), out);
        }
    }
}

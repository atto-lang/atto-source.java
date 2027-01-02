package dev.oreslang;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** std.assert is the module of atto-spec language/standard-assert-module-v1.md, from atto-common-source. */
@Timeout(60)
final class SharedAssertModuleTest {
    private static final String IMPORT = "import module assert from std.assert;\n";

    private static String run(String imports, String main) throws Exception {
        return LinkedGuest.run(imports + "pub fnc main(): void {\n" + main + "\n}\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "import assert from std.assert;", "import namespace assert from std.assert;",
            "import ns assert from std.assert;", "import module assert from std.assert;",
            "import module assert from \"atto.std/assert\";"})
    void everyImportOfTheSpecificationWorks(String form) throws Exception {
        assertEquals("ok", run(form + "\n", """
                assert.true(1 eq 1);
                assert.false(1 eq 2);
                assert.equal(42, 42);
                assert.equal("abc", "a" + "bc");
                assert.not_equal(42, 43);
                stdio.stdout.write("ok");"""));
    }

    @Test
    void aFailedCheckThrowsAnAssertionError() throws Exception {
        for (String[] check : new String[][] {
                {"assert.true(1 eq 2)", "assert.true: expected true"},
                {"assert.false(1 eq 1)", "assert.false: expected false"},
                {"assert.equal(1, 2)", "assert.equal: values differ"},
                {"assert.not_equal(\"a\", \"a\")", "assert.not_equal: values are equal"},
                {"assert.fail(\"stop here\")", "stop here"}})
            assertEquals("true|" + check[1], run(IMPORT, """
                    try { %s; stdio.stdout.write("went on"); } catch (e) {
                      stdio.stdout.write(e is type assert.AssertionError);
                      stdio.stdout.write("|");
                      stdio.stdout.write(e.message);
                    }""".formatted(check[0])));
    }

    @ParameterizedTest
    @ValueSource(strings = {"assert.true(1);", "assert.equal(1, \"1\");", "assert.equal(1);", "assert.same(1, 1);"})
    void wrongCallsDoNotCompile(String call) {
        assertThrows(RuntimeException.class, () -> run(IMPORT, call));
    }

    /** Programs from before the specification import std/assert and get answers, not errors. */
    @Test
    void theOlderModuleKeepsItsName() throws Exception {
        assertEquals("false", run("import module Assert from \"std/assert\";\n",
                "stdio.stdout.write(Assert.equal(1, 2));"));
    }
}

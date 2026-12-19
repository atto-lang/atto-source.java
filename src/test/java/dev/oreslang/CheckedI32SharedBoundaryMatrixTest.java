package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.compiler.CheckedI32PrimitiveCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;
import static org.junit.jupiter.api.Assertions.*;

/** Strict shared static-profile qualification; conservative rejections are not guest passes. */
final class CheckedI32SharedBoundaryMatrixTest {
    @TempDir Path root;
    private static final String BLOB = "55976da3e81412321747a07e8318585d3fa3c340";
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000, 8);
    private record Case(String id, String source, String admission, List<Object> expected) {}
    private record Matrix(List<Integer> vectors, List<Case> cases) {}

    private static List<Object> outcomes(JsonParser p) throws Exception {
        assertEquals(JsonToken.START_ARRAY, p.currentToken());
        var result = new ArrayList<Object>();
        while (p.nextToken() != JsonToken.END_ARRAY) {
            if (p.currentToken() == JsonToken.VALUE_NUMBER_INT) result.add(p.getIntValue());
            else {
                assertEquals(JsonToken.VALUE_STRING, p.currentToken());
                assertEquals("CHECKED_OVERFLOW", p.getText());
                result.add(p.getText());
            }
        }
        return List.copyOf(result);
    }

    private static List<Case> cases(JsonParser p) throws Exception {
        assertEquals(JsonToken.START_ARRAY, p.currentToken());
        var result = new ArrayList<Case>();
        while (p.nextToken() != JsonToken.END_ARRAY) {
            assertEquals(JsonToken.START_OBJECT, p.currentToken());
            String id = null, source = null, admission = null;
            List<Object> expected = null;
            while (p.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                String key = p.currentName();
                p.nextToken();
                switch (key) {
                    case "id" -> id = p.getText();
                    case "source" -> source = p.getText();
                    case "staticAdmission" -> admission = p.getText();
                    case "expected" -> expected = outcomes(p);
                    default -> p.skipChildren();
                }
            }
            assertNotNull(id);
            assertTrue(id.matches("[a-z][a-z0-9-]+"));
            assertNotNull(source);
            assertNotNull(admission);
            assertNotNull(expected);
            result.add(new Case(id, source, admission, expected));
        }
        return List.copyOf(result);
    }

    private static Matrix load() throws Exception {
        byte[] bytes;
        try (var in = CheckedI32SharedBoundaryMatrixTest.class.getResourceAsStream(
                "/conformance/checked-i32-guard-boundary-matrix-v1.json")) {
            assertNotNull(in);
            bytes = in.readAllBytes();
        }
        var digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
        assertEquals(BLOB, HexFormat.of().formatHex(digest.digest(bytes)));
        List<Integer> vectors = null;
        List<Case> cases = null;
        try (var p = new JsonFactory().createParser(bytes)) {
            assertEquals(JsonToken.START_OBJECT, p.nextToken());
            while (p.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                String key = p.currentName();
                p.nextToken();
                switch (key) {
                    case "schema" -> assertEquals("atto.checked-i32.guard-boundary-matrix.v1", p.getText());
                    case "status" -> assertEquals("SOURCE_ONLY_UNATTESTED", p.getText());
                    case "vectors" -> vectors = outcomes(p).stream().map(Integer.class::cast).toList();
                    case "cases" -> cases = cases(p);
                    default -> p.skipChildren();
                }
            }
            assertNull(p.nextToken());
        }
        assertNotNull(vectors);
        assertNotNull(cases);
        assertEquals(15, vectors.size());
        assertEquals(15, new HashSet<>(vectors).size());
        assertEquals(12, cases.size());
        var ids = new HashSet<String>();
        int admit = 0, deny = 0, overflow = 0;
        for (var c : cases) {
            assertTrue(ids.add(c.id()));
            assertEquals(15, c.expected().size());
            long traps = c.expected().stream().filter("CHECKED_OVERFLOW"::equals).count();
            overflow += (int) traps;
            if ("ADMIT".equals(c.admission())) {
                assertEquals(0, traps);
                admit++;
            } else {
                assertEquals("E_CHECKED_I32_UNPROVEN", c.admission());
                assertTrue(traps > 0);
                deny++;
            }
        }
        assertEquals(10, admit);
        assertEquals(2, deny);
        assertEquals(3, overflow);
        return new Matrix(vectors, cases);
    }

    @Test
    void qualifyUnchangedStaticSources() throws Exception {
        Matrix m = load();
        var checks = new ArrayList<Executable>();
        for (Case c : m.cases()) {
            checks.add(() -> {
                Path output = root.resolve(c.id());
                if (!"ADMIT".equals(c.admission())) {
                    var error = assertThrows(IllegalArgumentException.class,
                            () -> CheckedI32PrimitiveCompiler.compile(c.source(), "main", 1, BUDGET, output),
                            c.id());
                    assertTrue(error.getMessage().startsWith("RT-CHECKED-I32:"), error::toString);
                    assertFalse(Files.exists(output), c.id());
                    return;
                }
                // Do not treat conservative rejection of a shared ADMIT as a pass.
                CheckedI32PrimitiveCompiler.compile(c.source(), "main", 1, BUDGET, output);
                try (var loader = new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
                    var method = Class.forName("RtPrimitiveModule", true, loader)
                            .getDeclaredMethod("main", int.class);
                    method.setAccessible(true);
                    for (int i = 0; i < m.vectors().size(); i++)
                        assertEquals(c.expected().get(i), method.invoke(null, m.vectors().get(i)),
                                c.id() + " input=" + m.vectors().get(i));
                }
            });
        }
        assertAll("shared static-profile case qualification", checks);
        System.out.println("JAVA_SHARED_I32_STATIC_PASS sources=10 values=150 denials=2 blob=" + BLOB);
    }
}

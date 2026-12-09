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
import static org.junit.jupiter.api.Assertions.*;

/** Executes the exact shared conformance fixture through the actual checked compiler. */
final class CheckedI32GuardBoundaryMatrixTest {
    @TempDir Path root;
    private static final String RESOURCE = "/conformance/checked-i32-guard-boundary-matrix-v1.json";
    private static final String GIT_BLOB = "55976da3e81412321747a07e8318585d3fa3c340";
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000, 8);
    private record Fixture(String id, String source, List<Object> expected, String admission) {}
    private record Corpus(List<Integer> vectors, List<Fixture> cases) {}

    private static Corpus corpus() throws Exception {
        byte[] bytes;
        try (var stream = CheckedI32GuardBoundaryMatrixTest.class.getResourceAsStream(RESOURCE)) {
            assertNotNull(stream);
            bytes = stream.readAllBytes();
        }
        var digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
        assertEquals(GIT_BLOB, HexFormat.of().formatHex(digest.digest(bytes)));
        var vectors = new ArrayList<Integer>();
        var cases = new ArrayList<Fixture>();
        var ids = new HashSet<String>();
        try (var p = new JsonFactory().createParser(bytes)) {
            assertEquals(JsonToken.START_OBJECT, p.nextToken());
            while (p.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                String field = p.currentName();
                p.nextToken();
                switch (field) {
                    case "schema" -> assertEquals("atto.checked-i32.guard-boundary-matrix.v1", p.getText());
                    case "status" -> assertEquals("SOURCE_ONLY_UNATTESTED", p.getText());
                    case "vectors" -> {
                        assertEquals(JsonToken.START_ARRAY, p.currentToken());
                        while (p.nextToken() != JsonToken.END_ARRAY) {
                            assertEquals(JsonToken.VALUE_NUMBER_INT, p.currentToken());
                            vectors.add(p.getIntValue());
                        }
                    }
                    case "cases" -> {
                        assertEquals(JsonToken.START_ARRAY, p.currentToken());
                        while (p.nextToken() != JsonToken.END_ARRAY) {
                            assertEquals(JsonToken.START_OBJECT, p.currentToken());
                            String id = null, source = null, admission = null;
                            var expected = new ArrayList<Object>();
                            while (p.nextToken() != JsonToken.END_OBJECT) {
                                assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                                String key = p.currentName();
                                p.nextToken();
                                switch (key) {
                                    case "id" -> id = p.getText();
                                    case "source" -> source = p.getText();
                                    case "staticAdmission" -> admission = p.getText();
                                    case "expected" -> {
                                        assertEquals(JsonToken.START_ARRAY, p.currentToken());
                                        while (p.nextToken() != JsonToken.END_ARRAY) {
                                            if (p.currentToken() == JsonToken.VALUE_NUMBER_INT) {
                                                expected.add(p.getIntValue());
                                            } else {
                                                assertEquals(JsonToken.VALUE_STRING, p.currentToken());
                                                assertEquals("CHECKED_OVERFLOW", p.getText());
                                                expected.add(p.getText());
                                            }
                                        }
                                    }
                                    default -> p.skipChildren();
                                }
                            }
                            assertNotNull(id);
                            assertTrue(id.matches("[a-z][a-z0-9-]+") && ids.add(id));
                            assertNotNull(source);
                            assertTrue("ADMIT".equals(admission) || "E_CHECKED_I32_UNPROVEN".equals(admission));
                            assertEquals(15, expected.size());
                            cases.add(new Fixture(id, source, List.copyOf(expected), admission));
                        }
                    }
                    default -> p.skipChildren();
                }
            }
            assertNull(p.nextToken());
        }
        assertEquals(15, vectors.size());
        assertEquals(15, new HashSet<>(vectors).size());
        assertEquals(12, cases.size());
        int admitted = 0, denied = 0, overflows = 0;
        for (Fixture f : cases) {
            long traps = f.expected().stream().filter("CHECKED_OVERFLOW"::equals).count();
            overflows += Math.toIntExact(traps);
            if ("ADMIT".equals(f.admission())) {
                assertEquals(0L, traps, f.id());
                admitted++;
            } else {
                assertTrue(traps > 0, f.id());
                denied++;
            }
        }
        assertEquals(10, admitted);
        assertEquals(2, denied);
        assertEquals(3, overflows);
        return new Corpus(List.copyOf(vectors), List.copyOf(cases));
    }

    @Test
    void exactStaticProfileMatrix() throws Exception {
        Corpus corpus = corpus();
        int values = 0, denials = 0;
        var failures = new ArrayList<String>();
        for (Fixture f : corpus.cases()) {
            Path output = root.resolve(f.id());
            try {
                if (f.admission().equals("E_CHECKED_I32_UNPROVEN")) {
                    var error = assertThrows(IllegalArgumentException.class,
                            () -> CheckedI32PrimitiveCompiler.compile(f.source(), "main", 1, BUDGET, output));
                    assertTrue(error.getMessage().startsWith("RT-CHECKED-I32: arithmetic result may exceed signed i32"),
                            error::toString);
                    assertFalse(Files.exists(output));
                    denials++;
                } else {
                    CheckedI32PrimitiveCompiler.compile(f.source(), "main", 1, BUDGET, output);
                    try (var loader = new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
                        var method = Class.forName("RtPrimitiveModule", true, loader).getDeclaredMethod("main", int.class);
                        assertEquals(int.class, method.getReturnType());
                        method.setAccessible(true);
                        for (int i = 0; i < corpus.vectors().size(); i++) {
                            assertInstanceOf(Integer.class, f.expected().get(i));
                            assertEquals(f.expected().get(i), method.invoke(null, corpus.vectors().get(i)),
                                    f.id() + " input=" + corpus.vectors().get(i));
                            values++;
                        }
                    }
                }
            } catch (Exception | AssertionError error) {
                failures.add(f.id() + ": " + error);
                System.err.println("JAVA_I32_MATRIX_CASE_FAILURE " + failures.getLast());
            }
        }
        System.out.println("JAVA_I32_STATIC_MATRIX_INVENTORY values=" + values + " static_denials=" + denials
                + " failures=" + failures.size());
        assertTrue(failures.isEmpty(), failures::toString);
        assertEquals(150, values);
        assertEquals(2, denials);
        System.out.println("JAVA_I32_STATIC_MATRIX_PASS values=150 static_denials=2");
    }
}

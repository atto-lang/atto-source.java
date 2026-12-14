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
final class CheckedI32SharedGuestCorpusTest {
    @TempDir Path root;
    private static final String RESOURCE = "/conformance/checked-i32-guarded-guest-v1.json";
    private static final String GIT_BLOB = "feb5b7b3ddeb226af4a96005c87be33821390470";
    private static final RealtimePrimitiveCompiler.Budget BUDGET =
            new RealtimePrimitiveCompiler.Budget(1000, 8);
    private record Fixture(String id, String source, List<Integer> expected,
                           String profileExpectation, Integer witness) {}
    private record Corpus(List<Integer> vectors, List<Fixture> positive, List<Fixture> negative) {}

    private static List<Integer> integers(JsonParser p) throws Exception {
        assertEquals(JsonToken.START_ARRAY, p.currentToken());
        var values = new ArrayList<Integer>();
        while (p.nextToken() != JsonToken.END_ARRAY) {
            assertEquals(JsonToken.VALUE_NUMBER_INT, p.currentToken());
            values.add(p.getIntValue());
        }
        return List.copyOf(values);
    }

    private static List<Fixture> fixtures(JsonParser p) throws Exception {
        assertEquals(JsonToken.START_ARRAY, p.currentToken());
        var entries = new ArrayList<Fixture>();
        while (p.nextToken() != JsonToken.END_ARRAY) {
            assertEquals(JsonToken.START_OBJECT, p.currentToken());
            String id = null, source = null, profile = null;
            List<Integer> expected = List.of();
            Integer witness = null;
            while (p.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                String field = p.currentName();
                p.nextToken();
                switch (field) {
                    case "id" -> id = p.getText();
                    case "source" -> source = p.getText();
                    case "expected" -> expected = integers(p);
                    case "profileExpectation" -> profile = p.getText();
                    case "overflowWitness" -> witness = p.getIntValue();
                    default -> p.skipChildren();
                }
            }
            assertNotNull(id);
            assertTrue(id.matches("[a-z0-9-]+"));
            assertNotNull(source);
            entries.add(new Fixture(id, source, expected, profile, witness));
        }
        return List.copyOf(entries);
    }

    private static Corpus corpus() throws Exception {
        byte[] bytes;
        try (var stream = CheckedI32SharedGuestCorpusTest.class.getResourceAsStream(RESOURCE)) {
            assertNotNull(stream, "shared corpus missing");
            bytes = stream.readAllBytes();
        }
        var digest = MessageDigest.getInstance("SHA-1");
        digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.UTF_8));
        assertEquals(GIT_BLOB, HexFormat.of().formatHex(digest.digest(bytes)));
        List<Integer> vectors = null;
        List<Fixture> positive = null, negative = null;
        try (var p = new JsonFactory().createParser(bytes)) {
            assertEquals(JsonToken.START_OBJECT, p.nextToken());
            while (p.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                String field = p.currentName();
                p.nextToken();
                switch (field) {
                    case "schema" -> assertEquals("atto.checked-i32.guarded-guest.v1", p.getText());
                    case "status" -> assertEquals("SOURCE_ONLY_UNATTESTED", p.getText());
                    case "vectors" -> vectors = integers(p);
                    case "positive" -> positive = fixtures(p);
                    case "negative" -> negative = fixtures(p);
                    default -> p.skipChildren();
                }
            }
            assertNull(p.nextToken());
        }
        assertNotNull(vectors); assertNotNull(positive); assertNotNull(negative);
        assertEquals(9, vectors.size()); assertEquals(10, positive.size()); assertEquals(8, negative.size());
        var ids = new HashSet<String>();
        for (var f : positive) assertTrue(ids.add(f.id()));
        for (var f : negative) assertTrue(ids.add(f.id()));
        return new Corpus(vectors, positive, negative);
    }

    @Test
    void positiveSourcesCompileAndExecuteEverySharedVector() throws Exception {
        Corpus corpus = corpus();
        int count = 0;
        for (Fixture f : corpus.positive()) {
            Path output = root.resolve(f.id());
            assertEquals(corpus.vectors().size(), f.expected().size());
            CheckedI32PrimitiveCompiler.compile(f.source(), "main", 1, BUDGET, output);
            try (var loader = new URLClassLoader(new java.net.URL[]{output.toUri().toURL()})) {
                var method = Class.forName("RtPrimitiveModule", true, loader).getDeclaredMethod("main", int.class);
                method.setAccessible(true);
                for (int i = 0; i < corpus.vectors().size(); i++) {
                    assertEquals(f.expected().get(i), method.invoke(null, corpus.vectors().get(i)),
                            f.id() + " input=" + corpus.vectors().get(i));
                    count++;
                }
            }
        }
        assertEquals(90, count);
        System.out.println("CHECKED_I32_SHARED_POSITIVE_PASS sources=10 values=90 blob=" + GIT_BLOB);
    }

    @Test
    void profileNegativeSourcesRejectBeforeEmission() throws Exception {
        Corpus corpus = corpus();
        int count = 0;
        for (Fixture f : corpus.negative()) {
            assertEquals("REJECT_BEFORE_EMISSION", f.profileExpectation());
            assertNotNull(f.witness());
            Path output = root.resolve(f.id());
            var error = assertThrows(IllegalArgumentException.class,
                    () -> CheckedI32PrimitiveCompiler.compile(f.source(), "main", 1, BUDGET, output), f.id());
            assertTrue(error.getMessage().startsWith("RT-CHECKED-I32:"), error::toString);
            assertFalse(Files.exists(output), f.id());
            count++;
        }
        assertEquals(8, count);
        System.out.println("CHECKED_I32_SHARED_NEGATIVE_PASS sources=8 blob=" + GIT_BLOB);
    }
}

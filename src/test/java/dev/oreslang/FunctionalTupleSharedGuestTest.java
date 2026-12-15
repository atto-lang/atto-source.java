package dev.oreslang;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Actual strict frontend and JVM guest execution, not a Native Image receipt. */
final class FunctionalTupleSharedGuestTest {
    record Case(String kind, String id, String source, Long expected) {}
    static String hash(String algorithm, byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
    }
    static List<Case> corpus() throws Exception {
        byte[] raw = Files.readAllBytes(Path.of("src/test/resources/atto/functional-tuple/net-native-tuple-corpus-v1.json"));
        var git = MessageDigest.getInstance("SHA-1");
        git.update(("blob " + raw.length + "\0").getBytes(StandardCharsets.UTF_8));
        assertEquals("d9c3aa4bdb6df10b0a97d384fc5a0d9e7ab09aec", HexFormat.of().formatHex(git.digest(raw)));
        var out = new ArrayList<Case>();
        var kinds = new HashSet<String>();
        var ids = new HashSet<String>();
        boolean schema = false;
        try (var p = new JsonFactory().createParser(raw)) {
            assertEquals(JsonToken.START_OBJECT, p.nextToken());
            while (p.nextToken() != JsonToken.END_OBJECT) {
                assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                String key = p.currentName();
                p.nextToken();
                if (key.equals("schema")) {
                    assertEquals("atto.net.scalar-tuple-guest.v1", p.getText());
                    schema = true;
                } else if (key.equals("sourceBlob")) {
                    assertEquals("193249523cf18ef725f4900c30f3925c5bf8ce4b", p.getText());
                } else {
                    assertTrue(List.of("positive","negative","overflow").contains(key), key);
                    assertTrue(kinds.add(key), "duplicate group");
                    assertEquals(JsonToken.START_ARRAY, p.currentToken());
                    while (p.nextToken() != JsonToken.END_ARRAY) {
                        assertEquals(JsonToken.START_OBJECT, p.currentToken());
                        String id = null, source = null;
                        Long expected = null;
                        var fields = new HashSet<String>();
                        while (p.nextToken() != JsonToken.END_OBJECT) {
                            assertEquals(JsonToken.FIELD_NAME, p.currentToken());
                            String field = p.currentName();
                            assertTrue(fields.add(field), field);
                            p.nextToken();
                            switch (field) {
                                case "id" -> id = p.getText();
                                case "source" -> source = p.getText();
                                case "expected" -> expected = p.getLongValue();
                                default -> fail("unknown fixture field " + field);
                            }
                        }
                        assertNotNull(id);
                        assertNotNull(source);
                        assertTrue(ids.add(id), "duplicate " + id);
                        assertEquals(key.equals("positive"), expected != null);
                        out.add(new Case(key,id,source,expected));
                    }
                }
            }
            assertNull(p.nextToken());
        }
        assertTrue(schema);
        assertEquals(23, out.size());
        assertEquals(13, out.stream().filter(c->c.kind().equals("positive")).count());
        assertEquals(8, out.stream().filter(c->c.kind().equals("negative")).count());
        assertEquals(2, out.stream().filter(c->c.kind().equals("overflow")).count());
        return out;
    }

    @TestFactory
    Stream<DynamicTest> exactCanonicalGuestCorpus() throws Exception {
        return corpus().stream().map(c -> DynamicTest.dynamicTest(c.kind()+":"+c.id(), () -> {
            if (c.kind().equals("negative")) {
                // A restricted profile rejection must be a real compiler
                // diagnostic, never a JVM/link failure or guest crash.
                var e = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(c.source()), c.id());
                assertNotNull(e.getMessage());
                String diagnostic = switch (c.id()) {
                    case "reject-0" -> "E_TUPLE_PATTERN: duplicate or reserved binding";
                    case "reject-1" -> "E_TUPLE_PATTERN: exact flat int tuple required";
                    case "reject-2" -> "E_TUPLE_PATTERN: singleton requires trailing comma";
                    case "reject-3" -> "unknown name '_'";
                    case "reject-4", "reject-7" -> "E_TUPLE_PATTERN: exact int source provenance required";
                    case "reject-5" -> "unknown name 'missing'";
                    case "reject-6" -> "E_TUPLE_PATTERN: typed discard";
                    default -> throw new AssertionError(c.id());
                };
                assertTrue(e.getMessage().contains(diagnostic), e::getMessage);
                System.out.println("SHARED_TUPLE_DIAGNOSTIC "+c.id()+" "+e.getMessage().replace('\n',' '));
            } else {
                var checked = OresCompiler.parseAndTypeCheckStrictAtto(c.source());
                String name = c.id()+".atto";
                try (var lease = OresLanguage.openPrecheckedProgram(name,c.source(),checked);
                     Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                    var source = Source.newBuilder(OresLanguage.ID,c.source(),name)
                        .mimeType(OresLanguage.MIME_TYPE).buildLiteral();
                    if (c.kind().equals("positive")) {
                        var value = context.eval(source);
                        assertTrue(value.fitsInLong(),c.id());
                        assertEquals(c.expected().longValue(),value.asLong(),c.id());
                    } else {
                        var e = assertThrows(PolyglotException.class,()->context.eval(source),c.id());
                        assertTrue(e.getMessage().contains("ORES_I64_OVERFLOW"),e::getMessage);
                    }
                }
            }
            System.out.println("SHARED_TUPLE_PASS "+c.kind()+" "+c.id()+" "+
                hash("SHA-256",c.source().getBytes(StandardCharsets.UTF_8)));
        }));
    }

    @TestFactory
    Stream<DynamicTest> exactWidthRejectionControls() {
        return Stream.of(
            "fnc probe(i32 x): int { return (x,2) |> |(_,b)| -> b; }",
            "fnc probe(i64 x): int { return (1,x) |> |(a,_)| -> a; }",
            "fnc probe(uint x): int { return (x,2) |> |(a,b)| -> b; }",
            "fnc probe(Tuple[int,int] x): int { return x |> |(a,b)| -> a+b; }"
        ).map(src -> DynamicTest.dynamicTest(src, () -> {
            var failure=assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(src));
            assertTrue(failure.getMessage().contains("E_TUPLE_PATTERN: exact int source provenance required"),
                    failure::getMessage);
        }));
    }

    @TestFactory
    Stream<DynamicTest> scopeAndReturnWidthControls() {
        return Stream.of(
            "pub fnc main(): i32 { return (1,2) |> |(a,b)| -> a+b; }",
            "pub fnc main(): i64 { return (1,2) |> |(a,b)| -> a+b; }"
        ).map(src -> DynamicTest.dynamicTest(src, () -> {
            var failure=assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheckStrictAtto(src));
            assertTrue(failure.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"),
                    failure::getMessage);
        }));
    }

    @org.junit.jupiter.api.Test
    void shadowedNameAndNestedPatternKeepLexicalScope() throws Exception {
        String src="pub fnc main(): int { const int a=99; return (5,8) |> |(a,b)| -> ((a,2) |> |(a,b)| -> a*b)+b; }";
        var checked=OresCompiler.parseAndTypeCheckStrictAtto(src);
        try(var lease=OresLanguage.openPrecheckedProgram("shadowed.atto",src,checked);
            Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(18L,ctx.eval(Source.newBuilder(OresLanguage.ID,src,"shadowed.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong());
        }
    }
}

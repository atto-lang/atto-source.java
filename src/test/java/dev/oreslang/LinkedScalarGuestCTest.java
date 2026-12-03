package dev.oreslang;

import dev.oreslang.compiler.LinkedScalarGuestC;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class LinkedScalarGuestCTest {
    @TempDir Path temp;
    private static final String ENTRY="src/main.atto";
    private record Outcome(int status,String output) {}
    private Outcome run(List<String> command, Path dir) throws Exception {
        Path log=dir.resolve("process.log");
        Process p=new ProcessBuilder(command).directory(dir.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if(!p.waitFor(30,TimeUnit.SECONDS)) {
            p.destroyForcibly(); throw new AssertionError("process timeout");
        }
        return new Outcome(p.exitValue(),Files.readString(log));
    }
    private void nativeOutcome(Map<String,String> input,int status,String expected) throws Exception {
        String c=LinkedScalarGuestC.emit(input,ENTRY);
        var reverse=new LinkedHashMap<String,String>();
        input.keySet().stream().sorted(java.util.Comparator.reverseOrder())
                .forEach(k->reverse.put(k,input.get(k)));
        assertEquals(c,LinkedScalarGuestC.emit(reverse,ENTRY));
        for(String cc:List.of("gcc","clang")) {
            Path dir=Files.createTempDirectory(temp,cc);
            Files.writeString(dir.resolve("guest.c"),c);
            var built=run(List.of(cc,"-std=c11","-O2","-Wall","-Wextra","-Werror",
                    "-pedantic","-fsanitize=undefined","-fno-sanitize-recover=all",
                    "guest.c","-o","guest"),dir);
            assertEquals(0,built.status,built::output);
            Files.delete(dir.resolve("guest.c"));
            var actual=run(List.of("./guest"),dir);
            assertEquals(status,actual.status,actual::output);
            assertEquals(expected,actual.output);
        }
    }
    private static Map<String,String> linked(String expression) {
        return Map.of("src/leaf.atto","pub fnc add(int a,int b): int { return a+b; }",
                "src/middle.atto","import fnc {add} from \"./leaf.atto\"; "
                        +"pub fnc twice(int x): int { return add(x,x); }",
                ENTRY,"import fnc {twice} from \"./middle.atto\"; "
                        +"pub fnc main(): int { return "+expression+"; }");
    }

    @Test void actualOfflineTransitiveGuestAndDeterministicEmission() throws Exception {
        nativeOutcome(linked("twice(21)"),0,"42\n");
    }
    @Test void actualOfflineSignedBoundaryAndNegativeResult() throws Exception {
        nativeOutcome(Map.of(ENTRY,"pub fnc main(): int { return -9223372036854775808; }"),
                0,"-9223372036854775808\n");
        nativeOutcome(Map.of(ENTRY,"pub fnc main(): int { return 3 - 17; }"),0,"-14\n");
    }
    @Test void actualOfflineOverflowStopsWithoutUndefinedArithmetic() throws Exception {
        nativeOutcome(linked("twice(9223372036854775807)"),70,"ORES_I64_OVERFLOW\n");
        nativeOutcome(Map.of(ENTRY,"pub fnc main(): int { return 9223372036854775807 * 2; }"),
                70,"ORES_I64_OVERFLOW\n");
        nativeOutcome(Map.of(ENTRY,"pub fnc main(): int { return -(-9223372036854775808); }"),
                70,"ORES_I64_OVERFLOW\n");
    }
    @Test void unsupportedProgramsRejectRatherThanInterpret() {
        for(String source:List.of(
                "pub fnc main(): bool { return true; }",
                "pub fnc main(): int { return 4 / 2; }",
                "pub fnc main(): int { return main(); }",
                "pub fnc main(): int { val int x = 7; return x; }",
                "pub fnc main(int x): int { return x; }",
                "pub fnc main(): int { return 1; } pub fnc bad(): int { return 4 / 2; }")) {
            assertThrows(IllegalArgumentException.class,
                    ()->LinkedScalarGuestC.emit(Map.of(ENTRY,source),ENTRY),source);
        }
        assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emit(
                Map.of(ENTRY,"import fnc {missing} from \"./missing.atto\"; pub fnc main(): int { return 1; }"),ENTRY));
        assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emit(
                Map.of("src/main.ores","pub fnc main(): int { return 1; }"),"src/main.ores"));
    }

    @Test void checkedLinkedWidthWitnessDoesNotPermitErasedWidthConversions() {
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        Map<String,String> valid = Map.of(
                "src/helper.atto", "pub fnc ident(int x): int { return x; }",
                ENTRY, "import fnc {ident} from \"./helper.atto\"; pub fnc main(): int { return ident(42); }");
        assertDoesNotThrow(() -> compiler.compileStrictAtto(valid));
        Map<String,String> wrongArgument = Map.of(
                "src/helper.atto", valid.get("src/helper.atto"),
                ENTRY, "import fnc {ident} from \"./helper.atto\"; pub fnc main(i32 x): int { return ident(x); }");
        var a = assertThrows(IllegalArgumentException.class, () -> compiler.compileStrictAtto(wrongArgument));
        assertTrue(a.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"), a::getMessage);
        Map<String,String> wrongResult = Map.of(
                "src/helper.atto", valid.get("src/helper.atto"),
                ENTRY, "import fnc {ident} from \"./helper.atto\"; pub fnc main(): i32 { return ident(42); }");
        var b = assertThrows(IllegalArgumentException.class, () -> compiler.compileStrictAtto(wrongResult));
        assertTrue(b.getMessage().contains("ATTO_STRICT_INCOMPATIBLE_EQUALITY_TYPES"), b::getMessage);
        assertEquals(valid.keySet(), compiler.compileStrictAtto(valid).reusedUnits());
    }

    @Test void immutableLocalsEvaluateOnceAndPreserveLinkedCalls() throws Exception {
        nativeOutcome(Map.of("src/helper.atto","pub fnc twice(int x): int { return x+x; }",
                ENTRY,"import fnc {twice} from \"./helper.atto\"; pub fnc main(): int { "
                +"const int a = twice(10); const int b = a; const int c = b+1; return c+c; }"),0,"42\n");
        nativeOutcome(Map.of(ENTRY,"pub fnc main(): int { const int ignored = 2+3; return 7; }"),0,"7\n");
    }
    @Test void unusedLocalInitializersStillTrap() throws Exception {
        var rejection = assertThrows(dev.oreslang.compiler.SourceUnitDiagnosticException.class,
                () -> LinkedScalarGuestC.emit(Map.of(ENTRY,
                        "pub fnc main(): int { const int ignored = 9223372036854775807+1; return 7; }"), ENTRY));
        assertTrue(rejection.detail().contains("E_CONST_OVERFLOW"), rejection::getMessage);
        assertEquals(ENTRY, rejection.unitId());
        String runtime = "pub fnc evaluate(int x): int { const int ignored = x+1; return 7; } ";
        nativeOutcome(Map.of(ENTRY,runtime+"pub fnc main(): int { return evaluate(9223372036854775807); }"),70,"ORES_I64_OVERFLOW\n");
        nativeOutcome(Map.of(ENTRY,runtime+"pub fnc main(): int { return evaluate(1); }"),0,"7\n");
        nativeOutcome(Map.of("src/helper.atto","pub fnc twice(int x): int { return x+x; }",
                ENTRY,"import fnc {twice} from \"./helper.atto\"; "
                +"pub fnc evaluate(int x): int { const int ignored = twice(x); return 7; } "
                +"pub fnc main(): int { return evaluate(9223372036854775807); }"),70,"ORES_I64_OVERFLOW\n");
        // Retain prior qualified direct imported-call and positive runtime controls.
        nativeOutcome(Map.of(ENTRY,"pub fnc evaluate(int x): int { const int ignored = x+1; return 7; } "
                +"pub fnc main(): int { return evaluate(42); }"),0,"7\n");
        nativeOutcome(Map.of("src/helper.atto","pub fnc twice(int x): int { return x+x; }",
                ENTRY,"import fnc {twice} from \"./helper.atto\"; pub fnc main(): int { "
                +"const int ignored = twice(9223372036854775807); return 7; }"),70,"ORES_I64_OVERFLOW\n");
    }
    @Test void localsRejectUnsupportedBindings() {
        for(String source:List.of(
                "pub fnc main(): int { let int x = 1; return x; }",
                "pub fnc main(): int { const x = 1; return x; }",
                "pub fnc main(): int { const i32 x = 1; return 7; }",
                "pub fnc main(): int { const int x = 1; const int x = 2; return x; }",
                "pub fnc main(): int { const int x = y; const int y = 2; return x; }")) {
            assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emit(Map.of(ENTRY,source),ENTRY),source);
        }
    }

    private static Map<String,String> branching(String comparison,String arguments) {
        return Map.of("src/helper.atto","pub fnc bump(int x): int { return x+1; }",
                ENTRY,"import fnc {bump} from \"./helper.atto\"; "
                +"pub fnc evaluate(int a,int b): int { const int x = a+0; do if x "
                +comparison+" b then return bump(x); else return b-1; fi } "
                +"pub fnc main(): int { return evaluate("+arguments+"); }");
    }

    @Test void terminalBranchSelectsExactlyOneReturningArm() throws Exception {
        nativeOutcome(branching(">", "0,-9223372036854775808"),0,"1\n");
        nativeOutcome(branching("<", "9223372036854775807,0"),0,"-1\n");
        nativeOutcome(branching("<", "0,-9223372036854775808"),70,"ORES_I64_OVERFLOW\n");
        nativeOutcome(branching(">", "9223372036854775807,0"),70,"ORES_I64_OVERFLOW\n");
        for(String op:List.of("eq","neq","<","<=",">",">=")) {
            boolean yes=Set.of("eq","<=",">=").contains(op);
            nativeOutcome(branching(op,"7,7"),0,yes?"8\n":"6\n");
        }
    }

    @Test void rejectUnsupportedControlFlowRatherThanInterpret() {
        for(String source:List.of(
                "pub fnc main(): int { do if true then return 1; else return 2; fi }",
                "pub fnc main(): int { do if 1 eq 1 then return 1; fi return 2; }",
                "pub fnc main(): int { do if 1 eq 1 then const int x = 1; return x; else return 2; fi }")) {
            assertThrows(IllegalArgumentException.class,()->LinkedScalarGuestC.emit(Map.of(ENTRY,source),ENTRY),source);
        }
    }


    private record SharedBranchVector(String id,String operator,String a,String b,String kind,String value) {}
    @Test void exactSharedTerminalBranchCorpusCompilesAndRuns() throws Exception {
        var templates = new LinkedHashMap<String,String>();
        var vectors = new java.util.ArrayList<SharedBranchVector>();
        String entry = null;
        try (var in = getClass().getResourceAsStream("/conformance/linked-scalar-terminal-branch-v1.json")) {
            assertNotNull(in, "missing exact shared fixture");
            try (var p = new com.fasterxml.jackson.core.JsonFactory().createParser(in)) {
                var object = com.fasterxml.jackson.core.JsonToken.START_OBJECT;
                var endObject = com.fasterxml.jackson.core.JsonToken.END_OBJECT;
                var array = com.fasterxml.jackson.core.JsonToken.START_ARRAY;
                var endArray = com.fasterxml.jackson.core.JsonToken.END_ARRAY;
                assertEquals(object,p.nextToken());
                while (p.nextToken() != endObject) {
                    String field = p.currentName(); p.nextToken();
                    switch (field) {
                        case "entry" -> entry = p.getText();
                        case "files" -> {
                            assertEquals(object,p.currentToken());
                            while(p.nextToken()!=endObject) {
                                String name=p.currentName(); p.nextToken();
                                assertNull(templates.put(name,p.getText()));
                            }
                        }
                        case "cases" -> {
                            assertEquals(array,p.currentToken());
                            while(p.nextToken()!=endArray) {
                                assertEquals(object,p.currentToken());
                                var fields=new LinkedHashMap<String,String>();
                                while(p.nextToken()!=endObject) {
                                    String name=p.currentName(); p.nextToken();
                                    if(name.equals("expected")) {
                                        assertEquals(object,p.currentToken());
                                        while(p.nextToken()!=endObject) {
                                            String key=p.currentName(); p.nextToken();
                                            assertNull(fields.put(key,p.getText()));
                                        }
                                    } else assertNull(fields.put(name,p.getText()));
                                }
                                vectors.add(new SharedBranchVector(fields.get("id"),fields.get("operator"),
                                        fields.get("a"),fields.get("b"),fields.get("kind"),fields.get("value")));
                            }
                        }
                        default -> p.skipChildren();
                    }
                }
                assertNull(p.nextToken());
            }
        }
        assertEquals(ENTRY,entry);
        assertEquals(Set.of("src/helper.atto",ENTRY),templates.keySet());
        assertEquals(294,vectors.size());
        var ids=new java.util.HashSet<String>();
        int returned=0,trapped=0;
        for(var vector:vectors) {
            assertNotNull(vector.id());
            assertTrue(ids.add(vector.id()),vector.id());
            assertTrue(Set.of("eq","neq","<","<=",">",">=").contains(vector.operator()));
            Long.parseLong(vector.a()); Long.parseLong(vector.b());
            var sources=new LinkedHashMap<>(templates);
            sources.put(ENTRY,templates.get(ENTRY).replace("@OP@",vector.operator())
                    .replace("@A@",vector.a()).replace("@B@",vector.b()));
            if(vector.kind().equals("return")) {
                Long.parseLong(vector.value());
                nativeOutcome(sources,0,vector.value()+"\n"); returned++;
            } else {
                assertEquals("checked_integer_overflow",vector.kind());
                assertNull(vector.value());
                nativeOutcome(sources,70,"ORES_I64_OVERFLOW\n"); trapped++;
            }
        }
        assertEquals(252,returned); assertEquals(42,trapped);
        System.out.printf("LINKED_SCALAR_SHARED_CORPUS_PASS vectors=%d returns=%d traps=%d native_outcomes=%d%n",
                vectors.size(),returned,trapped,2*vectors.size());
    }

}

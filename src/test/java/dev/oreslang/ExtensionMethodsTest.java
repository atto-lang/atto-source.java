package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.ExtensionMethods;
import dev.oreslang.compiler.LinkedScalarGuestC;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.compiler.RealtimePrimitiveCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Extension methods v1 on int, bool and string (atto-spec proposals/extension-methods-v1.md). */
final class ExtensionMethodsTest {
    private static final String ENTRY = "main.atto";
    private static final String INC = "extension mtd (int self) inc(): int { return self + 1; }\n";
    private static final String INTS = """
            use namespace ints;
            pub extension mtd (int self) is_even(): bool { return self.half() * 2 == self; }
            pub extension mtd (int self) add_twice(int amount): int { return self + double(amount); }
            extension mtd (int self) half(): int { return Integer.div_trunc(self, 2); }
            pub fnc double(int n): int { return n * 2; }
            """;

    @TempDir Path temp;

    private record Ran(int result, String stdout) { }

    private Path write(String main, String... files) throws Exception {
        for (int i = 0; i < files.length; i += 2) Files.writeString(temp.resolve(files[i]), files[i + 1]);
        return Files.writeString(temp.resolve("main.atto"), main);
    }

    private Ran run(String main, String... files) throws Exception {
        Path entry = write(main, files);
        LinkedProgramRunner.validate(entry);
        var out = new ByteArrayOutputStream();
        var result = LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, new ByteArrayOutputStream());
        return new Ran(result.exitStatus(), out.toString(StandardCharsets.UTF_8));
    }

    private int result(String main, String... files) throws Exception { return run(main, files).result(); }

    private void rejects(String code, String main, String... files) throws Exception {
        Path entry = write(main, files);
        var failure = assertThrows(IllegalArgumentException.class, () -> LinkedProgramRunner.validate(entry));
        assertTrue(failure.getMessage().contains(code), failure.getMessage());
        assertFalse(failure.getMessage().contains("$extension$"), failure.getMessage());
    }

    private static String main(String body) { return "pub fnc main(): int { " + body + " }\n"; }

    // Declarations

    @Test
    void everyReceiverSpellingDeclaresTheSameFunction() {
        List<Ast.Program> spellings = java.util.stream.Stream.of(
                "extension mtd (int self) inc(): int { return self + 1; }",
                "extension mtd (self: int) inc(): int { return self + 1; }",
                "extension mtd (i64 self) inc(): int { return self + 1; }").map(Parser::parse).toList();
        assertEquals(1, spellings.stream().distinct().count());
        var fn = (Ast.FunctionDecl) spellings.getFirst().modules().getFirst().declarations().getFirst();
        assertEquals("int", ExtensionMethods.receiverOf(fn));
        assertEquals("inc", ExtensionMethods.methodName(fn.name()));
        assertEquals(Ast.Visibility.PRIVATE, fn.visibility());
    }

    @Test
    void transparentAliasesOfTheFileAreFollowed() throws Exception {
        assertEquals(4, result("type Count = int;\nextension mtd (Count self) inc(): int { return self + 1; }\n"
                + main("return 3.inc();")));
    }

    @Test
    void extensionStaysAnOrdinaryIdentifier() throws Exception {
        assertEquals(7, result("fnc extension(int n): int { return n + 1; }\n"
                + main("val mtd = 5; val extension_of = extension(mtd); return extension_of + 1;")));
        assertEquals(31, result("import extension from \"./ints.atto\";\n"
                + main("return extension.add_twice(11, 10);"), "ints.atto", INTS));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "E_EXTENSION_RECEIVER | (Option<int> self) f(): int { return 0; }",
            "E_EXTENSION_RECEIVER | (List<int> self) f(): int { return 0; }",
            "E_EXTENSION_RECEIVER | (Shape self) f(): int { return 0; }",
            "E_EXTENSION_RECEIVER | (Cell<int> self) f(): int { return 0; }",
            "E_EXTENSION_RECEIVER | (mut self: int) f(): int { return 0; }",
            "E_EXTENSION_RECEIVER | (mut self: float) f(): int { return 0; }",
            "E_EXTENSION_OWNED | (Cat self) f(): int { return 0; }",
            "E_UNSUPPORTED | (float self) f(): int { return 0; }",
            "E_UNSUPPORTED | (u8 self) f(): int { return 0; }",
            "E_UNSUPPORTED | (int self) f<T>(T x): int { return 0; }",
            "E_UNSUPPORTED | (int self) f(int k): int { val a = arguments; return a[0]; }",
            "E_EXTENSION_SHADOWS_MEMBER | (bool self) to_string(): string { return \"x\"; }",
            "E_EXTENSION_SHADOWS_MEMBER | (int self) size(): int { return 0; }",
            "E_EXTENSION_SHADOWS_MEMBER | (string self) length(): int { return 0; }",
            "E_EXTENSION_SHADOWS_MEMBER | (int self) apply(): int { return 0; }",
            "E_DUPLICATE | (int self) main(): int { return 0; }",
            "named 'self' | (int) f(): int { return 0; }",
            "named 'self' | (int n) f(): int { return 0; }",
    })
    void invalidDeclarationsReject(String code, String declaration) throws Exception {
        rejects(code, "define interface Shape as end\ndefine class Cat as end\n"
                + "define class Cell<T> as pub let T item; end\n"
                + "extension mtd " + declaration + "\n" + main("return 0;"));
    }

    @Test
    void onlyFilesDeclareExtensionsAndOnlyPubModifiesThem() throws Exception {
        rejects("E_UNSUPPORTED", "define module m as\n" + INC + "end\n" + main("return 0;"));
        rejects("E_UNSUPPORTED", "async " + INC + main("return 0;"));
        rejects("", "define class C as\n" + INC + "end\n" + main("return 0;"));
        rejects("", "export pub fnc inc;\npub " + INC + main("return 0;"));
    }

    @Test
    void aNameBelongsToOneExtensionOrFunctionWhateverTheOrder() throws Exception {
        for (String other : List.of("extension mtd (bool self) inc(): int { return 1; }\n",
                "fnc inc(int a, int b): int { return a; }\n")) {
            rejects("E_DUPLICATE", INC + other + main("return 0;"));
            rejects("E_DUPLICATE", other + INC + main("return 0;"));
        }
    }

    // Resolution and evaluation

    @Test
    void callsChainNestAndRecurse() throws Exception {
        assertEquals(15, result(INC + """
                extension mtd (int self) add(int k): int { return self.inc() + k; }
                extension mtd (bool self) to_int(): int { if self then return 1; fi return 0; }
                extension mtd (int self) sum(): int { if self <= 0 then return 0; fi return self + (self - 1).sum(); }
                """ + main("return 3.sum().inc().add(1).inc() + true.to_int() + 2.inc().inc() + false.to_int();")));
    }

    @Test
    void membersWinAndNeverFallBack() throws Exception {
        String shout = "extension mtd (string self) shout(): string { return self + \"!\"; }\n";
        assertEquals(6, result(shout + main("return \"ab\".shout().length + \"abc\".trim().length;")));
        rejects("", shout + main("if \"a\".starts_with(1) then return 1; fi return 0;"));
        // A class method of the same name is a member of another type.
        assertEquals(53, result(INC + """
                define class Box as
                    pub let int n;
                    constructor(int n) { self.n = n; }
                    pub mtd inc(): int { return 50; }
                end
                """ + main("val b = new Box(2); return b.inc() + b.n.inc();")));
    }

    @Test
    void receiverThenArgumentsRunOnceInOrder() throws Exception {
        Ran ran = run("""
                fnc trace(int x): int { stdio.println(x); return x; }
                extension mtd (int self) digits(int a, int b): int { return self * 100 + a * 10 + b; }
                """ + main("return trace(1).digits(trace(2), trace(3));"));
        assertEquals(new Ran(123, "1\n2\n3\n"), ran);
    }

    @Test
    void integerDivisionInABodyGivesADouble() throws Exception {
        assertEquals("2.5\n", run("extension mtd (int self) halved(): float { return self / 2; }\n"
                + main("stdio.println(5.halved()); return 0;")).stdout());
    }

    @Test
    void callsWorkInLoopsLambdasAndConditionals() throws Exception {
        assertEquals(5, result(INC + main("""
                let i = 0;
                while i.inc() < 5 { set i <- i.inc(); }
                val f = |int x| -> x.inc();
                return f(i) == 5 ? i.inc() : 0;""")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "unknown int member | return 2.is_odd();",
            "unknown bool member | return true.inc();",
            "unknown string member | return \"a\".inc();",
            "unknown Option member | val o = Some(2); return o.inc();",
            "arity | return 2.inc(1);",
            "E_UNBOUND | return inc(2);",
            "E_UNSUPPORTED | val f = 2.inc; return 0;",
            "type arguments | return 2.inc<int>();",
    })
    void invalidCallsReject(String code, String body) throws Exception {
        rejects(code, INC + main(body));
    }

    @Test
    void onlyAnExactStaticReceiverMatches() throws Exception {
        rejects("unknown int member", INC + "fnc f(u8 n): int { return n.inc(); }\n" + main("return 0;"));
        rejects("E_UNSUPPORTED", INC + "fnc f<T>(T n): int { return n.inc(); }\n" + main("return f(1);"));
        rejects("E_UNSUPPORTED", INC + "fnc f(Any n): int { return n.inc(); }\n" + main("return f(1);"));
        assertEquals(2, result(INC + "fnc f(i64 n): int { return n.inc(); }\n" + main("return f(1);")));
    }

    @Test
    void selfCannotBeAssigned() throws Exception {
        rejects("E_IMMUTABLE_REBIND",
                "extension mtd (int self) reset(): int { set self <- 0; return self; }\n" + main("return 0;"));
    }

    // Imports

    @Test
    void importsActivateAliasesAndGroups() throws Exception {
        assertEquals(42, result("import extension is_even, add_twice as plus from \"./ints.atto\";\n"
                + main("if 20.is_even() then return 20.plus(11); fi return 0;"), "ints.atto", INTS));
        assertEquals(33, result("""
                import (extension [is_even, add_twice as plus], namespace ints) from "./ints.atto";
                """ + main("if 20.is_even() then return 20.plus(4) + ints.double(2) + 1; fi return 0;"), "ints.atto", INTS));
        assertEquals(9, result("import fnc double as is_even, extension is_even from \"./ints.atto\";\n"
                + main("if 4.is_even() then return is_even(4) + 1; fi return 0;"), "ints.atto", INTS));
    }

    @Test
    void aNamespaceCallsAnExtensionWithoutActivatingIt() throws Exception {
        String namespace = "import namespace ints from \"./ints.atto\";\n";
        assertEquals(42, result(namespace + main("return ints.add_twice(20, 11);"), "ints.atto", INTS));
        rejects("unknown int member", namespace + main("return 20.add_twice(11);"), "ints.atto", INTS);
        rejects("E_PRIVATE", namespace + main("return ints.half(4);"), "ints.atto", INTS);
        rejects("E_UNSUPPORTED", namespace + main("val f = ints.add_twice; return 0;"), "ints.atto", INTS);
    }

    @Test
    void aLocalValueHidesTheNamespace() throws Exception {
        assertEquals(77, result("import namespace ints from \"./ints.atto\";\n" + """
                define class P as
                    constructor() { }
                    pub mtd add_twice(int a, int b): int { return 77; }
                end
                """ + main("val ints = new P(); return ints.add_twice(20, 11);"), "ints.atto", INTS));
    }

    @Test
    void eachFileUsesItsOwnImports() throws Exception {
        String[] files = {
                "leaf.atto", "pub extension mtd (int self) step(): int { return self + 1; }\n",
                "tens.atto", "pub extension mtd (int self) step(): int { return self * 10; }\n",
                "middle.atto", "import extension step from \"./leaf.atto\";\n"
                        + "pub fnc twice(int n): int { return n.step().step(); }\n"};
        String twice = "import fnc twice from \"./middle.atto\";\n";
        assertEquals(120, result(twice + "import extension step from \"./tens.atto\";\n"
                + main("return twice(10).step();"), files));
        rejects("unknown int member", twice + main("return twice(10).step();"), files);
        rejects("E_UNBOUND", "import extension step from \"./middle.atto\";\n" + main("return 1.step();"), files);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "E_IMPORT_KIND | import extension double from",
            "E_IMPORT_KIND | import fnc is_even from",
            "E_IMPORT_KIND | export pub fnc is_even from",
            "E_PRIVATE | import extension half from",
            "E_UNBOUND | import extension is_odd from",
            "E_EXTENSION_SHADOWS_MEMBER | import extension is_even as call from",
            "E_EXTENSION_SHADOWS_MEMBER | import extension is_even as to_string from",
            "E_DUPLICATE | import extension is_even, add_twice as is_even from",
            "E_UNSUPPORTED | import extension is_even from pkg",
    })
    void invalidImportsReject(String code, String head) throws Exception {
        rejects(code, head + " \"./ints.atto\";\n" + main("return 0;"), "ints.atto", INTS);
    }

    @Test
    void conflictsRejectBeforeAnyCall() throws Exception {
        rejects("E_DUPLICATE", "import extension is_even from \"./ints.atto\";\n"
                + "extension mtd (int self) is_even(): bool { return true; }\n" + main("return 0;"), "ints.atto", INTS);
        // Another receiver is another key.
        assertEquals(1, result("import extension is_even from \"./ints.atto\";\n"
                + "extension mtd (bool self) is_even(): bool { return !self; }\n"
                + main("if 3.is_even().is_even() then return 1; fi return 0;"), "ints.atto", INTS));
    }

    // Actors

    @Test
    void actorsCallImportedExtensionsOnValuesButGainNoState() throws Exception {
        String worker = """
                import extension add_twice from "./ints.atto";
                define actor Worker as
                    state { let int n = 1; }
                    receive(ActorMail<int> mail): void { %s }
                end
                pub susp fnc main(): int {
                    val worker = spawn Worker();
                    worker.send(20);
                    for await const output of worker.outputs { return output.value; }
                    return 0;
                }
                """;
        assertEquals(42, result(worker.formatted("self.send(mail.value.add_twice(11)); self.end();"), "ints.atto", INTS));
        rejects("E_SEALED", worker.formatted("self.send(self.n.add_twice(11));"), "ints.atto", INTS);
        assertEquals(23, result(worker.formatted(
                "self.send(self.handle_state(critical-read |s| -> s.n.add_twice(11))); self.end();"), "ints.atto", INTS));
    }

    // Other compilation paths

    @Test
    void checkedProgramsHoldOnlyDirectCalls() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck(INC + main("return 2.inc().inc();"));
        assertFalse(checked.toString().contains("member=inc"), checked.toString());
    }

    @Test
    void theStrictProfileChecksAndRunsExtensions() throws Exception {
        String source = INC + main("if 2.inc() == 3 { return 2.inc().inc() + 1; } return 0;");
        OresCompiler.parseAndTypeCheckStrictAtto(source);
        IsolatePolicy policy = IsolatePolicy.developer();
        assertEquals(5, LinkedProgramRunner.runStrictStandaloneAtto(write(source), policy,
                RuntimePermissions.fromCapabilities(policy.capabilities()), PermissionCheckMode.COMPILE,
                ExecutionProfile.serverJit(), Set.of(), Map.of(), null, new ByteArrayOutputStream(),
                new ByteArrayOutputStream()).exitStatus());
    }

    @Test
    void theSingleSourceEvaluatorRunsExtensions() throws Exception {
        var out = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder(OresLanguage.ID).out(out).build()) {
            context.eval(Source.newBuilder(OresLanguage.ID,
                    INC + "pub fnc main(): void { stdio.println(2.inc()); }\n", "single.atto").buildLiteral());
        }
        assertEquals("3\n", out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theBytecodeAndCEmittersRefuseExtensions() throws Exception {
        String flip = "extension mtd (bool self) flip(): bool { return !self; }\n";
        for (String body : List.of("return x.flip();", "return x;")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.compileRealtimePrimitive(
                    flip + "pub fnc tick(bool x): bool { " + body + " }\n",
                    "tick", 1, new RealtimePrimitiveCompiler.Budget(200, 3), temp));
            assertTrue(failure.getMessage().contains("E_UNSUPPORTED"), failure.getMessage());
        }
        for (String source : List.of(INC + main("return 2.inc();"), INC + main("return 2;"))) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> LinkedScalarGuestC.emit(Map.of(ENTRY, source), ENTRY));
            assertTrue(failure.getMessage().contains("E_UNSUPPORTED"), failure.getMessage());
        }
        try (var files = Files.list(temp)) { assertEquals(0, files.count()); }
    }

    @Test
    void aSourceWithoutItsImportsIsRefused() {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(
                "import extension is_even from \"./ints.atto\";\n" + main("return 0;")));
        assertTrue(failure.getMessage().contains("E_UNSUPPORTED"), failure.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndAdmitLocal(INC + main("return 2.inc();")));
    }
}

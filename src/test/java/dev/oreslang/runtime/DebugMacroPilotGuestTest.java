package dev.oreslang.runtime;

import dev.oreslang.OresLanguage;
import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.DebugMacroPilot;
import dev.oreslang.compiler.OresCompiler;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DebugMacroPilotGuestTest {
    private static String hash(String source) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
    }
    private static Ast.Program compile(String source) throws Exception {
        return DebugMacroPilot.compile(source, "main.atto", hash(source));
    }
    private static Ast.Expr result(Ast.Program program) {
        var f = assertInstanceOf(Ast.FunctionDecl.class, program.modules().getFirst().declarations().getFirst());
        return assertInstanceOf(Ast.ReturnStmt.class, f.body().getLast()).value();
    }
    @Test void loweredNodeIsIdentityBoundAndCannotBeForged() throws Exception {
        String source = "pub fnc main() -> int { return expand! dbg(syntax expr 21 * 2); }";
        var node = assertInstanceOf(Ast.RuntimeCallExpr.class, result(compile(source)));
        assertEquals(DebugMacroPilot.OP, node.operation());
        assertEquals("21 * 2", DebugMacroPilot.requireSite(node).expression());
        assertEquals(1, node.arguments().size());
        var clone = new Ast.RuntimeCallExpr(node.operation(), node.arguments());
        assertThrows(IllegalArgumentException.class, () -> DebugMacroPilot.requireSite(clone));
        assertThrows(IllegalArgumentException.class, () -> DebugMacroPilot.compile(source + " ", "main.atto", hash(source)));
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(source));
    }

    @Test void closedPilotRejectsUnsupportedSourceAndWrongTypes() throws Exception {
        for (String expression : List.of("expand! dbg(const 42)", "expand! dbg(syntax expr 1, syntax expr 2)",
                "expand! dbg(syntax expr 42 /* secret */)", "expand! dbg(syntax expr \"secret\")",
                "expand! dbg(syntax expr x)", "dbg!(syntax expr 42)", "expand! dbg(syntax expr true)",
                "expand! dbg(syntax expr true + 1)", "expand! dbg()")) {
            String source = "pub fnc main() -> int { return " + expression + "; }";
            assertThrows(IllegalArgumentException.class, () -> compile(source), expression);
        }
        assertThrows(IllegalArgumentException.class, () -> compile(
                "pub fnc main() -> int { let int x = 42; return expand! dbg(syntax expr x); }"));
    }

    @Test void actualGuestNestedRecordsAndLocationMarker() throws Exception {
        String source = """
                pub fnc main() -> int {
                  expand! dbg();
                  return expand! dbg(syntax expr expand! dbg(syntax expr 20 + 1) * 2);
                }
                """;
        try (Context polyglot = IsolatePolicy.developer().restrictedContextBuilder().build()) {
            polyglot.initialize(OresLanguage.ID);
            polyglot.enter();
            try {
                OresContext runtime = OresContext.get(null);
                assertTrue(runtime.enableRootDebug(8));
                var ast = compile(source);
                var guest = Source.newBuilder(OresLanguage.ID, source, "main.atto").cached(false).build();
                try (var lease = OresLanguage.openPrecheckedProgram("main.atto", source, ast)) {
                    assertEquals(42L, polyglot.eval(guest).asLong());
                }
                assertEquals("[main.atto:2:3]\n", record(runtime));
                assertEquals("[main.atto:3:34] 20 + 1 = 21\n", record(runtime));
                assertEquals("[main.atto:3:10] expand! dbg(syntax expr 20 + 1) * 2 = 42\n", record(runtime));
                assertNull(runtime.pollRootDebug());
            } finally { polyglot.leave(); }
        }
    }

    @Test void untakenBranchAndFullPortPreserveResult() throws Exception {
        String source = """
                pub fnc main() -> int {
                  expand! dbg();
                  return false ? expand! dbg(syntax expr 7) : expand! dbg(syntax expr 42);
                }
                """;
        try (Context polyglot = IsolatePolicy.developer().restrictedContextBuilder().build()) {
            polyglot.initialize(OresLanguage.ID);
            polyglot.enter();
            try {
                OresContext runtime = OresContext.get(null);
                assertTrue(runtime.enableRootDebug(1));
                var ast = compile(source);
                var guest = Source.newBuilder(OresLanguage.ID, source, "main.atto").cached(false).build();
                try (var lease = OresLanguage.openPrecheckedProgram("main.atto", source, ast)) {
                    assertEquals(42L, polyglot.eval(guest).asLong());
                }
                assertEquals("[main.atto:2:3]\n", record(runtime));
                assertNull(runtime.pollRootDebug());
            } finally { polyglot.leave(); }
        }
    }

    @Test void checkedProgramCannotBeReusedUnderDifferentSourceOrIdentity() throws Exception {
        String source = "pub fnc main() -> int { return expand! dbg(syntax expr 42); }";
        var program = compile(source);
        var binding = DebugMacroPilot.executionBinding(program);
        assertNotNull(binding);
        var node = assertInstanceOf(Ast.RuntimeCallExpr.class, result(program));
        assertEquals("42", binding.requireSite(node).expression());
        DebugMacroPilot.verifyProgramSource(program, "main.atto", source);
        assertThrows(IllegalArgumentException.class,
                () -> DebugMacroPilot.verifyProgramSource(program, "other.atto", source));
        assertThrows(IllegalArgumentException.class,
                () -> DebugMacroPilot.verifyProgramSource(program, "main.atto", source + " "));
        var clone = new Ast.Program(program.namespace(), program.imports(), program.modules());
        assertNull(DebugMacroPilot.executionBinding(clone));
        var copiedNode = new Ast.RuntimeCallExpr(node.operation(), node.arguments());
        assertThrows(IllegalArgumentException.class, () -> binding.requireSite(copiedNode));
        try (Context polyglot = IsolatePolicy.developer().restrictedContextBuilder().build()) {
            polyglot.initialize(OresLanguage.ID);
            polyglot.enter();
            try {
                OresContext runtime = OresContext.get(null);
                assertTrue(runtime.enableRootDebug(4));
                // A trusted host is not an executing root-main turn.
                assertEquals(42L, runtime.applyDebugScalarPilot(binding, node, 42L));
                assertNull(runtime.pollRootDebug());
                var guest = Source.newBuilder(OresLanguage.ID, source, "main.atto").cached(false).build();
                try (var lease = OresLanguage.openPrecheckedProgram("main.atto", source, program)) {
                    assertEquals(42L, polyglot.eval(guest).asLong());
                }
                assertEquals("[main.atto:1:32] 42 = 42\n", record(runtime));
                assertNull(runtime.pollRootDebug());
            } finally { polyglot.leave(); }
        }
    }

    @Test void untakenBranchIsSilentEvenWithSpareCapacity() throws Exception {
        String source = """
                pub fnc main() -> int {
                  expand! dbg();
                  return false ? expand! dbg(syntax expr 7) : expand! dbg(syntax expr 42);
                }
                """;
        try (Context polyglot = IsolatePolicy.developer().restrictedContextBuilder().build()) {
            polyglot.initialize(OresLanguage.ID);
            polyglot.enter();
            try {
                OresContext runtime = OresContext.get(null);
                assertTrue(runtime.enableRootDebug(4));
                var guest = Source.newBuilder(OresLanguage.ID, source, "main.atto").cached(false).build();
                try (var lease = OresLanguage.openPrecheckedProgram("main.atto", source, compile(source))) {
                    assertEquals(42L, polyglot.eval(guest).asLong());
                }
                assertEquals("[main.atto:2:3]\n", record(runtime));
                assertTrue(record(runtime).endsWith(" 42 = 42\n"));
                assertNull(runtime.pollRootDebug());
            } finally { polyglot.leave(); }
        }
    }

    @Test void deniedOutputStillReturnsOriginalScalar() throws Exception {
        String source = "pub fnc main() -> int { return expand! dbg(syntax expr 42); }";
        var policy = IsolatePolicy.developer().withoutCapabilities(IsolatePolicy.Capability.STDOUT);
        try (Context polyglot = policy.restrictedContextBuilder().build()) {
            polyglot.initialize(OresLanguage.ID);
            polyglot.enter();
            try {
                OresContext runtime = OresContext.get(null);
                assertFalse(runtime.enableRootDebug(1));
                var guest = Source.newBuilder(OresLanguage.ID, source, "main.atto").cached(false).build();
                try (var lease = OresLanguage.openPrecheckedProgram("main.atto", source, compile(source))) {
                    assertEquals(42L, polyglot.eval(guest).asLong());
                }
                assertNull(runtime.pollRootDebug());
            } finally { polyglot.leave(); }
        }
    }

    private static String record(OresContext runtime) {
        byte[] record = runtime.pollRootDebug();
        assertNotNull(record);
        return new String(record, StandardCharsets.UTF_8);
    }
}

package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class FunctionalLocalStreamLoweringTest {
    private static final String SOURCE = """
            import module support from "./support.atto";
            import namespace stream as lazy from std.stream;
            susp fnc run(String level, ActorRef<LogCache> logs) -> int {
              val input = stdio.in.stream();
              val output = input
                |> lazy.map(|line| -> support.decode(line))
                |> lazy.filter(|event| -> event.level eq level)
                |> lazy.map_async(susp |event| -> { return await support.lookup(take! event, logs); })
                |> lazy.map(|row| -> support.encode(take! row));
              await lazy.write_lines(output, stdio.out);
              return 0;
            }
            """;

    private static Ast.FunctionDecl run(Ast.Program program) {
        return program.modules().getFirst().declarations().stream()
                .filter(Ast.FunctionDecl.class::isInstance).map(Ast.FunctionDecl.class::cast).findFirst().orElseThrow();
    }

    @Test void pipelineProducesOneCheckedPullLoopAndOnePhysicalSinkCall() {
        Ast.Program parsed = Parser.parse(SOURCE);
        assertEquals(1, parsed.imports().size(), "the compiler-owned descriptor namespace is discharged");
        Ast.BlockStmt scope = assertInstanceOf(Ast.BlockStmt.class, run(parsed).body().getFirst());
        assertTrue(scope.localStreamTerminal());
        Ast.LoopStmt loop = assertInstanceOf(Ast.LoopStmt.class, scope.body().getFirst());
        Ast.BindingStmt read = assertInstanceOf(Ast.BindingStmt.class, loop.body().getFirst());
        assertEquals("Result", read.declaredType().name());
        assertEquals("Option", read.declaredType().arguments().getFirst().name());
        assertEquals("IoError", read.declaredType().arguments().get(1).name());
        var input = assertInstanceOf(Ast.ChannelOpExpr.class, read.initializer());
        assertEquals(Ast.WaitMode.BLOCKING, input.mode());
        assertEquals(Ast.ChannelOperation.READ, input.operation());
        Ast.BindingStmt mapped = assertInstanceOf(Ast.BindingStmt.class, loop.body().get(4));
        assertEquals(Ast.CallOrigin.STREAM_COPY_MAP_CALLBACK,
                assertInstanceOf(Ast.CallExpr.class, mapped.initializer()).origin());
        Ast.IfStmt filter = assertInstanceOf(Ast.IfStmt.class, loop.body().get(5));
        Ast.UnaryExpr negated = assertInstanceOf(Ast.UnaryExpr.class, filter.branches().getFirst().condition());
        assertEquals(Ast.CallOrigin.STREAM_FILTER_CALLBACK,
                assertInstanceOf(Ast.CallExpr.class, negated.operand()).origin());
        assertInstanceOf(Ast.ContinueStmt.class, filter.branches().getFirst().body().getFirst());
        Ast.BindingStmt awaited = assertInstanceOf(Ast.BindingStmt.class, loop.body().get(6));
        Ast.AwaitExpr await = assertInstanceOf(Ast.AwaitExpr.class, awaited.initializer());
        Ast.CallExpr call = assertInstanceOf(Ast.CallExpr.class, await.expression());
        Ast.RuntimeCallExpr transfer = assertInstanceOf(Ast.RuntimeCallExpr.class, call.arguments().getFirst());
        assertEquals("take", transfer.operation());
        assertInstanceOf(Ast.NameExpr.class, transfer.arguments().getFirst());
        Ast.BindingStmt encoded = assertInstanceOf(Ast.BindingStmt.class, loop.body().get(7));
        assertEquals(Ast.CallOrigin.STREAM_MOVE_MAP_CALLBACK,
                assertInstanceOf(Ast.CallExpr.class, encoded.initializer()).origin());
        Ast.ExprStmt sink = assertInstanceOf(Ast.ExprStmt.class, loop.body().getLast());
        Ast.CallExpr write = assertInstanceOf(Ast.CallExpr.class, sink.expression());
        assertEquals(new Ast.MemberExpr(new Ast.MemberExpr(new Ast.NameExpr("stdio"), "out"), "write_line"),
                write.callee());
        assertEquals(List.of(new Ast.ReturnStmt(new Ast.LiteralExpr(0L))), run(parsed).body().subList(1, 2));
    }

    @Test void rejectsPlanEscapeSuspensionAndUnprovedCaptures() {
        for (String invalid : new String[] {
                SOURCE.replace("await lazy.write_lines", "val escaped = output; await lazy.write_lines"),
                SOURCE.replace("return 0;", "return output;"),
                SOURCE.replace("susp |event|", "|event|"),
                SOURCE.replace("lazy.filter(|event|", "lazy.filter(susp |event|"),
                SOURCE.replace("event.level eq level", "support.consume(take! event)"),
                SOURCE.replace("event.level eq level", "event.level eq unknown"),
                SOURCE.replace("String level", "mut String level"),
                SOURCE.replace("susp fnc run", "fnc run"),
                SOURCE.replace("support.lookup(take! event", "support.lookup(event"),
                SOURCE.replace("support.decode(line)", "await support.decode(line)")
        }) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(invalid), invalid);
        }
    }
}

package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
final class TypedStaticSelectGuestTest {
    private static long run(String program) {
        OresCompiler.parseAndTypeCheck(program);
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            return context.eval(Source.newBuilder(OresLanguage.ID, program, "typed-selection.atto")
                    .mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong();
        }
    }

    @Test void eventAndResultTypesStayIndependentAcrossTheFutureBoundary() {
        String program = """
                define class Status as
                  pub val bool stopped;
                  pub val int code;
                end
                pub susp fnc main() -> int {
                  val Future<int> work = select<int> { default: -> 23 };
                  val Future<int> follower = select<int> { default: -> 19 };
                  val chosen = await select<Status> first over
                    when await work: int code -> new Status(false, code),
                    when await follower: int code -> new Status(true, code)
                  end;
                  if chosen.stopped do return 0; fi
                  return chosen.code + (await follower);
                }
                """;
        assertEquals(42, run(program));
    }

    @Test void bareSelectionRegistersOnceBeforeTheWriteAndEvaluatesOnlyTheWinner() {
        assertEquals(42, run("""
                pub susp fnc main() -> int {
                  val Channel<int> empty = Channel.new<int>(1);
                  val Channel<int> inbox = Channel.new<int>(0);
                  val Future<int> pending = select<int> fair {
                    when readch empty: int n -> new Array<int>().get(n),
                    when readch inbox: int n -> n + 2
                  };
                  writech inbox, 40;
                  return await pending;
                }
                """));
    }

    @Test void typedProbeDoesNotRetainAWaiterAndDefaultDoesNotDrain() {
        assertEquals(42, run("""
                pub susp fnc main() -> int {
                  val Channel<int> inbox = Channel.new<int>(1);
                  val Option<int> missed = try select<int> { when readch inbox: int n -> n };
                  val firstValue = await select<int> {
                    when readch inbox: int n -> n, default: -> 2
                  };
                  writech inbox, 40;
                  val Option<int> hit = try select<int> over when readch inbox: int n -> n end;
                  return missed.unwrap_or(0) + firstValue + hit.unwrap_or(0);
                }
                """));
    }

    @Test void awaitedArmMaySuspendWithoutFlatteningTheDeclaredResult() {
        assertEquals(42, run("""
                pub susp fnc main() -> int {
                  val Channel<int> inbox = Channel.new<int>(1);
                  writech inbox, 1;
                  val Future<int> f = select<int> { default: -> 41 };
                  return await select<int> { when readch inbox: int n -> n + (await f) };
                }
                """));
    }

    @Test void resultBindingAndArmAnnotationsSurviveNestedGenerics() {
        var parsed = Parser.parse("""
                fnc later(Future<int> pending) -> Future<Option<Option<int>>> {
                  return select<Option<Option<int>>> fair over
                    when await pending: int n (: Option<Option<int>>) -> Some(Some(n))
                  end;
                }
                """);
        var fn = (Ast.FunctionDecl) parsed.modules().getFirst().declarations().getFirst();
        var select = assertInstanceOf(Ast.SelectExpr.class, ((Ast.ReturnStmt) fn.body().getFirst()).value());
        assertEquals(Ast.WaitMode.NONBLOCKING, select.select().mode());
        assertEquals(fn.returnType().arguments().getFirst(), select.resultType());
        assertEquals(select.resultType(), select.armResultTypes().getFirst().orElseThrow());
        assertEquals("int", select.select().arms().getFirst().bindingType().name());
    }

    @Test void qualifiedNominalPayloadSurvivesLinkedExecution(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("support.atto"), """
                define pub module support as
                  pub define class PipelineStatus as
                    pub val bool follower_finished;
                    pub val int code;
                  end
                end
                """);
        Path entry = Files.writeString(root.resolve("main.atto"), """
                import module support from "./support.atto";
                pub susp fnc main() -> int {
                  val Future<int> work_done = select<int> { default: -> 42 };
                  val Future<int> follower_done = select<int> { default: -> 42 };
                  val selected = await select<support.PipelineStatus> fair over
                    when await work_done: int code -> new support.PipelineStatus(false, code),
                    when await follower_done: int code -> new support.PipelineStatus(true, code)
                  end;
                  return selected.code;
                }
                """);
        var result = LinkedProgramRunner.runWithExitStatus(entry, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), new ByteArrayOutputStream(), new ByteArrayOutputStream());
        assertEquals(42, result.exitStatus());
    }

    @Test void nestedGenericPayloadIsNotFlattened() {
        assertEquals(42, run("""
                pub susp fnc main() -> int {
                  val Channel<int> inbox = Channel.new<int>(1);
                  writech inbox, 42;
                  val selected = await select<Option<Option<int>>> over
                    when readch inbox: int n -> Some(Some(n))
                  end;
                  return selected.unwrap().unwrap();
                }
                """));
    }

    @Test void typedVoidSelectionTracksCompletionWithoutDiscardingAnError() {
        assertEquals(42, run("""
                fnc finish(int n) -> void { return; }
                pub susp fnc main() -> int {
                  val Channel<int> inbox = Channel.new<int>(1);
                  val Future<void> pending = select<void> { when readch inbox: int n -> finish(n) };
                  writech inbox, 17;
                  await pending;
                  return 42;
                }
                """));
    }

    @Test void aLosingArmMustStillTypeCheckAndSuspensionCannotLeakIntoADeferredArm() {
        for (String body : new String[]{
                "val f = select<int, bool> { when readch c: int x -> x };",
                "val f = select<int> { when readch c: bool x -> 1 };",
                "val f = select<int> { when readch c: int x -> x, default: -> true };",
                "val f = select<bool> { when readch c: int x (: int) -> x };",
                "val f = select<int> { when readch c: int x -> { return false; } };",
                "val int f = select<int> { when readch c: int x -> x };",
                "val f = nb select<int> { when readch c: int x -> x };",
                "val f = select<int> { when readch c: int x -> pending };",
                "val f = select<void> { when readch c: int x -> 1 };",
                "val f = select<borrow int> { when readch c: int x -> x };",
                "val f = select<int> { when readch c: int x -> await pending };",
                "val f = select<int> { when readch c: int x -> { return await pending; } };",
                "select<int> { when readch c: int x -> x };"
        }) {
            String program = "pub susp fnc main() -> int { val Channel<int> c = Channel.new<int>(1); "
                    + "val Future<int> pending = select<int> { default: -> 4 }; " + body + " return 42; }";
            assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(program), body);
        }
    }

    @Test void immediateAwaitRequiresASuspendingCaller() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                fnc compute(Future<int> f) -> int {
                  return await select<int> { when await f: int x -> x };
                }
                """));
    }
}

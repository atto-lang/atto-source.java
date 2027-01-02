package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;


import static org.junit.jupiter.api.Assertions.*;

final class TaskCaptureAdmissionIdentityTest {
    private static final String ITEM = "define class Item as pub let int x; end\n";

    private static String handoff(String formal, String caller) {
        return ITEM + "fnc start(" + formal + " item): Future<int> {"
                + " return task<int> { return item.x; }; }"
                + " pub susp fnc main(): int { val a = new Item(42); " + caller + " }";
    }

    @Test
    void childReadingAnOwnedRebindFieldRequiresAMove() {
        var program = OresCompiler.parseAndTypeCheck(handoff(
                "rebind Item", "return await start(take! a);"));
        var task = firstTask(program);
        var epoch = Ast.CheckedTaskCaptures.requireProgramEpoch(program);
        assertEquals(java.util.Map.of("item", Ast.TaskCaptureTransfer.MOVE),
                Ast.CheckedTaskCaptures.require(program, task, epoch).captureTransfers());
    }

    @Test
    void taskLocalShadowDoesNotConsumeTheParameter() {
        var program = OresCompiler.parseAndTypeCheck(ITEM + """
                fnc start(rebind Item item): Future<int> {
                  return task<int> { val item = new Item(2); return item.x; };
                }
                pub susp fnc main(): int {
                  val a = new Item(40); val t = start(a); return a.x + await t;
                }
                """);
        var epoch = Ast.CheckedTaskCaptures.requireProgramEpoch(program);
        assertTrue(Ast.CheckedTaskCaptures.require(program, firstTask(program), epoch)
                .captureTransfers().isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            E_TASK_CAPTURE | Item                   | return await start(a);
            E_TASK_CAPTURE | rebind borrow Item     | return await start(take! a);
            E_TASK_CAPTURE | rebind borrow mut Item | return await start(take! a);
            E_OWNERSHIP    | rebind Item            | return await start(a);
            E_OWNERSHIP    | rebind Item            | return await start(borrow! a);
            E_MOVED        | rebind Item            | val t = start(take! a); return a.x + await t;
            E_MOVED        | rebind Item            | try { return await start(take! a); } catch (e) { return a.x; }
            E_BORROW       | rebind Item            | val view = borrow! a; val t = start(take! a); return view.x;
            """)
    void captureCannotUpgradeALoanOrReviveTheCaller(String diagnostic, String formal, String caller) {
        var error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(handoff(formal, caller)));
        assertTrue(error.getMessage().contains(diagnostic), error::getMessage);
    }

    @Test
    void failedSubmissionDoesNotReturnTheCaptureToTheLauncher() {
        var error = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(ITEM + """
                fnc start(rebind Item item): Future<int> {
                  try { return task<int> { return item.x; }; }
                  catch (e) { return task<int> { return item.x; }; }
                }
                pub susp fnc main(): int { return await start(new Item(42)); }
                """));
        assertTrue(error.getMessage().contains("E_MOVED"), error::getMessage);
    }

    @Test
    void completeOwnershipPassPublishesExactTaskCaptureProof() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  const int value = 41;
                  let Future<int> child = task {
                    return value + 1;
                  };
                  stdio.stdout.write(await child);
                  return;
                }
                """);

        Ast.TaskExpr task = firstTask(checked);
        long epoch = Ast.CheckedTaskCaptures.requireProgramEpoch(checked);
        assertEquals(
                java.util.Map.of(
                        "value", Ast.TaskCaptureTransfer.COPY),
                Ast.CheckedTaskCaptures.require(
                        checked, task, epoch).captureTransfers());

        Ast.TaskExpr clone =
                new Ast.TaskExpr(task.domain(), task.body(), task.legacyNb());
        assertThrows(
                IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.require(
                        checked, clone, epoch));

        // Generic optimizer metadata transfer deliberately cannot mint Task
        // execution authority. A transformed Task must pass ownership checking
        // again as part of its resulting program.
        Ast.copyCheckedMetadata(task, clone);
        assertThrows(
                IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.require(
                        checked, clone, epoch));
    }

    @Test
    void writableCopyCaptureCarriesMoveMode() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  let int counter = 1;
                  let Future<int> child = task {
                    set counter <- counter + 1;
                    return counter;
                  };
                  stdio.stdout.write(await child);
                  return;
                }
                """);

        long epoch = Ast.CheckedTaskCaptures.requireProgramEpoch(checked);
        assertEquals(
                java.util.Map.of(
                        "counter", Ast.TaskCaptureTransfer.MOVE),
                Ast.CheckedTaskCaptures.require(
                        checked,
                        firstTask(checked),
                        epoch).captureTransfers());
    }

    @Test
    void explicitTakeOfCopyCaptureCarriesMoveMode() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  const int token = 41;
                  let Future<int> child = task {
                    return rt take token;
                  };
                  stdio.stdout.write(await child);
                  return;
                }
                """);

        long epoch = Ast.CheckedTaskCaptures.requireProgramEpoch(checked);
        assertEquals(
                java.util.Map.of(
                        "token", Ast.TaskCaptureTransfer.MOVE),
                Ast.CheckedTaskCaptures.require(
                        checked,
                        firstTask(checked),
                        epoch).captureTransfers());
    }

    @Test
    void explicitTakeOfCopyCaptureMovesParentAtTaskSubmission() {
        var failure = assertThrows(
                IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck("""
                        pub async fnc main(): void {
                          const int token = 41;
                          let Future<int> child = task {
                            return rt take token;
                          };
                          stdio.stdout.write(token);
                          stdio.stdout.write(await child);
                          return;
                        }
                        """));
        assertTrue(failure.getMessage().contains("moved"), failure::getMessage);
    }

    @Test
    void affineCaptureAdmissionCarriesMoveMode() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                define class Box as
                  pub let int value = 1;
                end
                pub async fnc main(): void {
                  let Box owner = new Box();
                  let Future<int> child = task {
                    return owner.value;
                  };
                  stdio.stdout.write(await child);
                  return;
                }
                """);

        long epoch = Ast.CheckedTaskCaptures.requireProgramEpoch(checked);
        assertEquals(
                java.util.Map.of(
                        "owner", Ast.TaskCaptureTransfer.MOVE),
                Ast.CheckedTaskCaptures.require(
                        checked,
                        firstTask(checked),
                        epoch).captureTransfers());
    }

    @Test
    void laterOwnershipFailurePreventsEarlierTaskAdmissionPublication() {
        TypeChecker.TypeCheckResult typed =
                TypeChecker.checkTypesWithDiagnostics(Parser.parse("""
                        define class Box as
                          pub let int value = 1;
                        end
                        pub async fnc main(): void {
                          const int value = 7;
                          let Future<int> child = task {
                            return value;
                          };
                          let Box owner = new Box();
                          let Box moved = owner;
                          stdio.stdout.write(owner.value);
                          return;
                        }
                        """));

        Ast.TaskExpr task = firstTask(typed.program());
        assertThrows(
                IllegalArgumentException.class,
                () -> OwnershipChecker.check(
                        typed.program(), typed.shortInferredAliases()));
        assertThrows(
                IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.requireProgramEpoch(
                        typed.program()));
    }

    @Test
    void successfulRecheckSupersedesEarlierProgramEpoch() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  const int value = 41;
                  let Future<int> child = task {
                    return value + 1;
                  };
                  stdio.stdout.write(await child);
                  return;
                }
                """);
        Ast.TaskExpr task = firstTask(checked);
        long firstEpoch =
                Ast.CheckedTaskCaptures.requireProgramEpoch(checked);

        OwnershipChecker.check(checked);
        long secondEpoch =
                Ast.CheckedTaskCaptures.requireProgramEpoch(checked);

        assertNotEquals(firstEpoch, secondEpoch);
        assertThrows(
                IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.require(
                        checked, task, firstEpoch));
        assertEquals(
                java.util.Map.of(
                        "value", Ast.TaskCaptureTransfer.COPY),
                Ast.CheckedTaskCaptures.require(
                        checked,
                        task,
                        secondEpoch).captureTransfers());
    }

    @Test
    void unsuccessfulRecheckCannotRetainPreviouslyValidTaskAuthority() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  const int value = 41;
                  let Future<int> child = task { return value + 1; };
                  stdio.stdout.write(await child);
                  return;
                }
                """);
        Ast.TaskExpr task = firstTask(checked);
        long accepted = Ast.CheckedTaskCaptures.requireProgramEpoch(checked);
        long failedAttempt = Ast.CheckedTaskCaptures.newCheckEpoch();
        Ast.CheckedTaskCaptures.beginCheck(checked, failedAttempt);

        // Simulate a checker that rejects the program after beginning a new
        // ownership pass. No publication occurs, and old roots fail closed.
        assertThrows(IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.requireProgramEpoch(checked));
        assertThrows(IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.require(checked, task, accepted));
        assertThrows(IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.publish(
                        checked, accepted, java.util.Map.of()));
    }

    @Test
    void failedRealImportedClassRecheckRevokesPreviouslyExecutableTask() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                define class Box as
                  pub let int value = 1;
                end
                pub async fnc main(): void {
                  const int value = 41;
                  let Future<int> child = task { return value + 1; };
                  stdio.stdout.write(await child);
                  return;
                }
                """);
        Ast.TaskExpr task = firstTask(checked);
        long originalEpoch =
                Ast.CheckedTaskCaptures.requireProgramEpoch(checked);
        Ast.ClassDecl existingClass = null;
        for (Ast.ModuleDecl module : checked.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (declaration instanceof Ast.ClassDecl cls
                        && cls.name().equals("Box")) {
                    existingClass = cls;
                }
            }
        }
        assertNotNull(existingClass,
                "fixture must contain a local class used to force linked-class conflict");
        Ast.ClassDecl duplicateClass = existingClass;

        // This is a real OwnershipChecker entrypoint failure, not an explicit
        // test-only call to beginCheck. The import is invalid because Box
        // already exists locally. The checker must revoke prior authorization
        // before it reports the conflicting linked class.
        assertThrows(IllegalArgumentException.class,
                () -> OwnershipChecker.checkWithImportedClasses(
                        checked, java.util.Map.of("Box", duplicateClass)));
        assertThrows(IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.requireProgramEpoch(checked));
        assertThrows(IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.require(
                        checked, task, originalEpoch));
    }

    @Test
    void unreferencedStagedCaptureCannotMintTaskTransferAuthority() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  const int value = 41;
                  const int unrelated = 9;
                  let Future<int> child = task { return value + 1; };
                  stdio.stdout.write(await child);
                  return;
                }
                """);
        Ast.TaskExpr task = firstTask(checked);
        long revoked = Ast.CheckedTaskCaptures.requireProgramEpoch(checked);
        long attempt = Ast.CheckedTaskCaptures.newCheckEpoch();
        Ast.CheckedTaskCaptures.beginCheck(checked, attempt);

        java.util.Map<Ast.TaskExpr,
                java.util.Map<String, Ast.TaskCaptureTransfer>> overbroad =
                java.util.Map.of(task, java.util.Map.of(
                        "value", Ast.TaskCaptureTransfer.COPY,
                        "unrelated", Ast.TaskCaptureTransfer.MOVE));
        var failure = assertThrows(IllegalArgumentException.class,
                () -> Ast.CheckedTaskCaptures.publish(
                        checked, attempt, overbroad));
        assertTrue(failure.getMessage().contains("unreferenced"),
                failure::getMessage);
        // Rejection is transactional: no staged authority or old epoch
        // becomes executable after the failed publication.
        assertThrows(IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.requireProgramEpoch(checked));
        assertThrows(IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.require(checked, task, revoked));

        var exact = java.util.Map.of(task, java.util.Map.of(
                "value", Ast.TaskCaptureTransfer.COPY));
        Ast.CheckedTaskCaptures.publish(checked, attempt, exact);
        assertEquals(attempt,
                Ast.CheckedTaskCaptures.requireProgramEpoch(checked));
        assertEquals(exact.get(task),
                Ast.CheckedTaskCaptures.require(
                        checked, task, attempt).captureTransfers());
    }

    @Test
    void supersededConcurrentCheckerCannotRepublishStaleTaskAuthority() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  const int value = 41;
                  let Future<int> child = task { return value; };
                  stdio.stdout.write(await child);
                  return;
                }
                """);
        Ast.TaskExpr task = firstTask(checked);
        long first = Ast.CheckedTaskCaptures.newCheckEpoch();
        Ast.CheckedTaskCaptures.beginCheck(checked, first);
        long replacement = Ast.CheckedTaskCaptures.newCheckEpoch();
        Ast.CheckedTaskCaptures.beginCheck(checked, replacement);

        java.util.Map<Ast.TaskExpr,
                java.util.Map<String, Ast.TaskCaptureTransfer>> captures =
                java.util.Map.of(task, java.util.Map.of(
                        "value", Ast.TaskCaptureTransfer.COPY));
        assertThrows(IllegalStateException.class,
                () -> Ast.CheckedTaskCaptures.publish(
                        checked, first, captures));
        Ast.CheckedTaskCaptures.publish(checked, replacement, captures);
        assertEquals(replacement,
                Ast.CheckedTaskCaptures.requireProgramEpoch(checked));
        assertEquals(captures.get(task),
                Ast.CheckedTaskCaptures.require(
                        checked, task, replacement).captureTransfers());
    }


    @Test
    void valueMatchPrefixShadowDoesNotMintOuterTaskCapture() {
        Ast.Program checked = OresCompiler.parseAndTypeCheck("""
                pub async fnc main(): void {
                  let Channel<int> shadowed = Channel.new<int>(1);
                  let Future<int> child = task {
                    return match<int> true over
                      on true -> ::
                        val int shadowed = 41;
                        return shadowed + 1;
                      end
                      on false -> 0;
                    end;
                  };
                  return;
                }
                """);

        Ast.TaskExpr task = firstTask(checked);
        long epoch = Ast.CheckedTaskCaptures.requireProgramEpoch(checked);
        assertEquals(
                java.util.Map.of(),
                Ast.CheckedTaskCaptures.require(
                        checked, task, epoch).captureTransfers());
    }

    private static Ast.TaskExpr firstTask(Ast.Program program) {
        for (Ast.ModuleDecl module : program.modules()) {
            for (Ast.Decl declaration : module.declarations()) {
                if (!(declaration instanceof Ast.FunctionDecl function)) {
                    continue;
                }
                for (Ast.Stmt statement : function.body()) {
                    if (statement instanceof Ast.ReturnStmt returned
                            && returned.value() instanceof Ast.TaskExpr task) {
                        return task;
                    }
                    if (statement instanceof Ast.BindingStmt binding
                            && binding.initializer() instanceof Ast.TaskExpr task) {
                        return task;
                    }
                }
            }
        }
        throw new AssertionError("expected TaskExpr in test program");
    }
}

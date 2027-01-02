package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class StaticNominalAotCompilerTest {
    @TempDir Path root;

    private static final String PROGRAM = """
            define class Child as
              pub let int value = 21;
            end
            define class Parent as
              pub let mut Child child;
            end
            fnc child(Parent p): Borrow<Child> { return p.child; }
            fnc update(mut Parent p): void {
              set p.child.value <- p.child.value + 1;
              return;
            }
            pub fnc main(): int {
              val Parent p = new Parent(new Child());
              val view = child(p);
              val old = view.value;
              update(borrow! p);
              return old + p.child.value - 1;
            }
            """;

    @Test
    void retainingPathsRequireTransferAndExecute() throws Exception {
        String item = "define class Item as pub let int x; end\n";
        String entry = "pub fnc main(): int { let mut Item a = new Item(41); return keep(take! a); }";
        String callback = """
                fnc save(rebind Item p): (fnc(int) => int) { return |int n| -> p.x + n; }
                pub fnc main(): int {
                  let mut Item a = new Item(41);
                  val f = save(take! a);
                  return f(1);
                }
                """;
        String collection = """
                fnc keep(rebind Item p): int {
                  val list = new Array<Item>();
                  list.add(take! p);
                  return list.pop().unwrap().x + 1;
                }
                """;
        String handler = """
                fnc keep(rebind Item p): int {
                  try { throw! new Error("caught"); }
                  catch (Error e) { val saved = take! p; return saved.x + 1; }
                }
                """;
        int index = 0;
        for (String program : java.util.List.of(callback, collection + entry, handler + entry)) {
            String name = "retained" + index++;
            assertEquals(42L, run(name, item + program));
            var denial = assertThrows(RuntimeException.class,
                    () -> run(name + "Loan", item + program.replace("take! a", "borrow! a")));
            assertTrue(denial.getMessage().contains("E_OWNERSHIP"), denial::getMessage);
        }
        assertThrows(RuntimeException.class, () -> run("shadowedError",
                "define class Error as pub let String message; end\n" + item + handler + entry));
    }

    @Test
    void transferSurvivesSuspensionAndParentReturn() throws Exception {
        String source = """
                define class Item as pub let int x; end
                susp fnc later(mut Item item): int {
                  await process.sleep_async(5);
                  set item.x <- item.x + 1;
                  return item.x;
                }
                fnc start(): Future<int> {
                  let mut Item a = new Item(41);
                  return task<int> { return later(take! a); };
                }
                pub susp fnc main(): int {
                  val int n = await start();
                  return n;
                }
                """;
        assertEquals(42L, run("ownedTask", source));
        String readOnly = source.replace("mut Item item", "rebind Item item");
        var denied = assertThrows(RuntimeException.class, () -> run("readOnlyAfterWait", readOnly));
        assertTrue(denied.getMessage().contains("E_MUTABILITY"), denied::getMessage);
        assertEquals(42L, run("replaceAfterWait", readOnly.replace(
                "set item.x <- item.x + 1;", "set item <- new Item(item.x + 1);")));
        assertEquals(42L, run("ownedAwait", source.replace("val int n = await start();",
                "let mut Item a = new Item(41); val int n = await later(take! a);")));
        var stale = assertThrows(RuntimeException.class, () -> run("stale", source.replace(
                "return task<int> { return later(take! a); };",
                "val Future<int> f = task<int> { return later(take! a); }; val stale = a.x; return f;")));
        assertTrue(stale.getMessage().contains("E_MOVED"), stale::getMessage);
        assertThrows(RuntimeException.class, () -> run("loan", source.replace("take! a", "borrow! a")));
    }

    @Test
    void checkedInterfaceResultKeepsItsWidthAndTransferContract() throws Exception {
        String source = """
                define class Cell as pub let int value; end
                define interface Sink as accept(rebind Cell cell): int; end
                define class Reader implements Sink as
                  pub accept(rebind Cell cell): int { return cell.value; }
                end
                fnc send(Sink sink, rebind Cell cell): int { return sink.accept(take! cell); }
                pub fnc main(): int {
                  let Sink reader = new Reader();
                  return send(reader, new Cell(42));
                }
                """;
        assertEquals(42L, run("throughInterface", source));
        assertEquals(42L, run("suspendedThroughInterface", source.replace("pub fnc main(): int {",
                "pub susp fnc main(): int { await process.sleep_async(1);")));
        var lent = assertThrows(RuntimeException.class,
                () -> run("lentToInterface", source.replace("accept(take! cell)", "accept(cell)")));
        assertTrue(lent.getMessage().contains("E_OWNERSHIP"), lent::getMessage);
    }

    @Test
    void localParameterReplacementNeedsRebind() throws Exception {
        String source = """
                define class Item as pub let int x; end
                fnc inspect(rebind Item p): int { set p <- new Item(42); return p.x; }
                pub fnc main(): int {
                  let mut Item a = new Item(41);
                  return inspect(take! a);
                }
                """;
        assertEquals(42L, run("replace", source));
        assertEquals(42L, run("replaceWritable", source.replace("rebind Item", "rebind mut Item")));
        assertEquals(41L, run("replaceLoan", source.replace("return inspect(take! a);",
                "val n = inspect(borrow! a); return a.x;")));
    }

    @Test
    void transferPreservesWritePermissionThroughLocalConstructor() throws Exception {
        String source = """
                define class Cell as pub let int value; end
                define class Box as
                  val Cell cell;
                  constructor(rebind Cell cell) { self.cell = take! cell; }
                  pub get(): int { return self.cell.value; }
                end
                fnc wrap(mut Cell kept, mut Cell lent): Box {
                  set lent.value <- lent.value + 1;
                  set kept.value <- kept.value + lent.value;
                  return new Box(take! kept);
                }
                pub fnc main(): int {
                  let mut Cell a = new Cell(20);
                  let mut Cell b = new Cell(10);
                  val box = wrap(take! a, borrow! b);
                  return box.get() + b.value;
                }
                """;
        assertEquals(42L, run("transfer", source));
        var readOnly = assertThrows(RuntimeException.class,
                () -> run("readOnly", source.replace("mut Cell kept", "rebind Cell kept")));
        assertTrue(readOnly.getMessage().contains("E_MUTABILITY"), readOnly::getMessage);
    }

    @Test
    void inferredReturnedFieldLoanEndsAtLastUse() throws Exception {
        Path entry = Files.writeString(root.resolve("main.atto"), PROGRAM);
        Path output = root.resolve("classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        assertEquals(3, generated.callableCount());
        assertEquals(2, generated.nominalCount());
        assertFalse(generated.javaSource().contains("OresEvalRootNode"));
        assertFalse(generated.javaSource().contains("Ast."));
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            var main = loader.loadClass(generated.binaryName());
            assertEquals(42L, main.getMethod("run").invoke(null));
            assertEquals(42L, main.getMethod("run").invoke(null));
            assertNotNull(main.getMethod("main", String[].class));
        }
    }

    @Test
    void liveLoanAndReadonlyProjectionRejectBeforeClassPublication() throws Exception {
        Path entry = Files.writeString(root.resolve("conflict.atto"), PROGRAM.replace(
                "val old = view.value;\n  update(borrow! p);",
                "update(borrow! p);\n  val old = view.value;"));
        Path output = root.resolve("conflict-classes");
        var conflict = assertThrows(RuntimeException.class,
                () -> StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output));
        assertTrue(conflict.getMessage().contains("E_BORROW"), conflict::toString);
        assertFalse(Files.exists(output));

        Path readonly = Files.writeString(root.resolve("readonly.atto"),
                PROGRAM.replace("let mut Child child", "let Child child"));
        Path readonlyOutput = root.resolve("readonly-classes");
        var error = assertThrows(RuntimeException.class,
                () -> StaticNominalAotCompiler.compileExecutable(readonly, Map.of(), readonlyOutput));
        assertTrue(error.getMessage().contains("E_MUTABILITY"), error::toString);
        assertFalse(Files.exists(readonlyOutput));
    }

    @Test
    void namedLifetimeSelectorUsesBothRealInputRecords() throws Exception {
        Path entry = Files.writeString(root.resolve("named.atto"), """
                define class Record as pub val int key; end
                fnc select_value<lt! a>(bool first, Borrow<Record, lt=a> left,
                        Borrow<Record, lt=a> right): Borrow<Record, lt=a> {
                    if first do return left; fi
                    return right;
                }
                pub fnc main(): int {
                    val left = new Record(84);
                    val right = new Record(42);
                    val n = select_value(true, left, right).key;
                    val d = select_value(false, left, right).key;
                    return n - d;
                }
                """);
        Path output = root.resolve("named-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(42L, loader.loadClass(generated.binaryName()).getMethod("run").invoke(null));
        }
        String escaping = Files.readString(entry).replace("val n = select_value(true, left, right).key;",
                "val view = select_value(true, left, right); val n = view.key;");
        Path invalid = Files.writeString(root.resolve("escaped.atto"), escaping);
        Path invalidOutput = root.resolve("escaped-classes");
        var error = assertThrows(RuntimeException.class, () ->
                StaticNominalAotCompiler.compileExecutable(invalid, Map.of(), invalidOutput));
        assertTrue(error.getMessage().contains("E_LIFETIME"), error::toString);
        assertFalse(Files.exists(invalidOutput));
    }

    /** 7 / 2 > 6 / 2 is true. A compiler that truncated would answer false. */
    @Test
    void divisionOfTwoIntsIsRefusedInsteadOfTruncated() throws Exception {
        Path entry = Files.writeString(root.resolve("divide.atto"), """
                pub fnc main(): int {
                    val int n = 7;
                    if n / 2 > 6 / 2 do return 42; fi
                    return 0;
                }
                """);
        Path output = root.resolve("divide-classes");
        var error = assertThrows(RuntimeException.class, () ->
                StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output));
        assertTrue(error.getMessage().contains("int / int gives a double"), error::toString);
        assertFalse(Files.exists(output));
    }

    @Test
    void closedNominalMethodWidthRequiresCompleteNoInheritanceGraph() throws Exception {
        String source = """
                define class Score as
                  pub val int points;
                  pub value(): int { return self.points; }
                  pub snapshot(): Score { return new Score(self.points); }
                end
                fnc read(Score score): int { return score.value(); }
                pub fnc main(): int {
                  val score = new Score(42);
                  val snapshot = score.snapshot();
                  if snapshot.points neq 42 do return 1; fi
                  return read(snapshot);
                }
                """;
        Path entry = Files.writeString(root.resolve("closed.atto"), source);
        Path output = root.resolve("closed-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(42L, loader.loadClass(generated.binaryName()).getMethod("run").invoke(null));
        }
        var openError = assertThrows(RuntimeException.class,
                () -> dev.oreslang.runtime.LinkedProgramRunner.validate(entry, Map.of(), null,
                        dev.oreslang.runtime.PermissionCheckMode.COMPILE, true));
        assertTrue(openError.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"), openError::toString);
        Path inherited = Files.writeString(root.resolve("inherited.atto"), source + """
                define class Child extends Score as end
                """);
        Path inheritedOutput = root.resolve("inherited-classes");
        var inheritedError = assertThrows(RuntimeException.class, () ->
                StaticNominalAotCompiler.compileExecutable(inherited, Map.of(), inheritedOutput));
        assertTrue(inheritedError.getMessage().contains("ATTO_STRICT_UNRESOLVED_NUMERIC_WIDTH"), inheritedError::toString);
        assertFalse(Files.exists(inheritedOutput));
    }

    @Test
    void checkedCompilerOwnedWidthsDoNotPresumeAnArbitraryMemberSignature() throws Exception {
        Path entry = Files.writeString(root.resolve("builtin.atto"), """
                fnc counters(HttpHandler handler, HttpExchange request, Array<int> values): int {
                  return handler.created + request.param_size("test") + values.size;
                }
                pub fnc main(): int { return 0; }
                """);
        assertNotNull(dev.oreslang.runtime.LinkedProgramRunner.validateStaticSourceGraph(entry, Map.of()));
        assertThrows(RuntimeException.class, () ->
                dev.oreslang.runtime.LinkedProgramRunner.validate(entry, Map.of(), null,
                        dev.oreslang.runtime.PermissionCheckMode.COMPILE, true));
    }

    @Test
    void checkedArrayReadAndAssignmentPreserveActualSourceWidth() throws Exception {
        Path entry = Files.writeString(root.resolve("array.atto"), """
                define class Value as
                  pub val int n;
                  pub get_value(): int { return self.n; }
                end
                pub fnc main(): int {
                  val Array<int> values = Array.of(20, 2);
                  val value = new Value(20);
                  let int result = 0;
                  val int original = values.get(0);
                  set result <- value.get_value();
                  return original + result + values[1];
                }
                """);
        Path output = root.resolve("array-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(42L, loader.loadClass(generated.binaryName()).getMethod("run").invoke(null));
        }
        Path wrong = Files.writeString(root.resolve("width.atto"), Files.readString(entry)
                .replace("Array<int> values = Array.of(20, 2)", "Array<i32> values = Array.of(20, 2)"));
        Path invalidOutput = root.resolve("width-classes");
        assertThrows(RuntimeException.class, () ->
                StaticNominalAotCompiler.compileExecutable(wrong, Map.of(), invalidOutput));
        assertFalse(Files.exists(invalidOutput));
    }

    @Test
    void routesMutableElementsAndOwnedSumsWithFrozenIdentityAndRealTailLoop() throws Exception {
        Path entry = Files.writeString(root.resolve("routing.atto"), """
                define class Cell as
                  pub let int value;
                end
                define class Registry as
                  val mut Array<Cell> cells = new Array<Cell>();
                  pub push(mut self)(int value): void { self.cells.add(new Cell(value)); return; }
                  pub increment(mut self)(): void {
                    val current = borrow! mut self.cells[0];
                    set current.value <- current.value + 1;
                    return;
                  }
                  pub sum(): int {
                    let int total = 0;
                    for (let int i = 0; i < self.cells.size; set i <- i + 1) {
                      val int current = self.cells[i].value;
                      set total <- total + current;
                    }
                    return total;
                  }
                  pub remove(mut self)(): Option<Cell> { return self.cells.pop(); }
                end
                define class Marker as final int value = 0; end
                fnc marker(): Shared<Marker> { return share! new Marker(); }
                fnc same(Shared<Marker> left, Shared<Marker> right): bool {
                  return left is right;
                }
                fnc answer(int value): Result<Cell, String> {
                  if value < 0 do return Err("negative"); fi
                  return Ok(new Cell(value));
                }
                fnc tail_count(int remaining, int count): int {
                  if remaining eq 0 do return count; fi
                  return tail_count(remaining - 1, count + 1);
                }
                pub fnc main(): int {
                  val registry = new Registry();
                  registry.push(19);
                  registry.push(21);
                  registry.increment();
                  if registry.sum() neq 41 do return 1; fi
                  val removed = registry.remove().unwrap();
                  val witness = marker();
                  val other = marker();
                  if !same(borrow! witness, borrow! witness) || same(borrow! witness, borrow! other) do return 2; fi
                  val outcome = answer(removed.value);
                  if outcome.is_err() do return 3; fi
                  val owned = outcome.unwrap();
                  if tail_count(5000, 0) neq 5000 do return 4; fi
                  return owned.value + 21;
                }
                """);
        Path output = root.resolve("routing-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(42L, loader.loadClass(generated.binaryName()).getMethod("run").invoke(null));
        }
        assertTrue(generated.javaSource().contains("continue tailLoop;"));
        Path invalid = Files.writeString(root.resolve("moved-sum.atto"), Files.readString(entry).replace(
                "return owned.value + 21;", "val second = outcome.unwrap(); return second.value;"));
        Path denied = root.resolve("moved-sum-classes");
        var error = assertThrows(RuntimeException.class,
                () -> StaticNominalAotCompiler.compileExecutable(invalid, Map.of(), denied));
        assertTrue(error.getMessage().contains("E_MOVED"), error::toString);
        assertFalse(Files.exists(denied));
    }

    @Test
    void actualInterfaceDispatchUsesGeneratedConcreteImplementation() throws Exception {
        Path entry = Files.writeString(root.resolve("interface.atto"), """
                define interface Policy as allowed(int value): bool; end
                define class Threshold implements Policy as
                  pub val int threshold;
                  pub allowed(int value): bool { return value >= self.threshold; }
                end
                fnc check(Policy policy, int value): bool { return policy.allowed(value); }
                pub fnc main(): int {
                  val first = new Threshold(20);
                  val second = new Threshold(50);
                  if check(first, 42) && !check(second, 42) do return 42; fi
                  return 1;
                }
                """);
        Path output = root.resolve("interface-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(42L, loader.loadClass(generated.binaryName()).getMethod("run").invoke(null));
        }
        assertTrue(generated.javaSource().contains("implements I"));
    }

    @Test
    void rejectsUnsupportedReachableOperationWithoutArtifact() throws Exception {
        Path entry = Files.writeString(root.resolve("option.atto"), """
                pub fnc main(): int {
                  val String value = " test ";
                  if value.trim() eq "test" do return 42; fi
                  return 1;
                }
                """);
        Path output = root.resolve("unsupported");
        var diagnostic = assertThrows(RuntimeException.class, () ->
                StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output));
        assertTrue(diagnostic.getMessage().startsWith("ATTO_STATIC_NOMINAL_AOT:"), diagnostic::toString);
        assertFalse(Files.exists(output));
    }

    @Test
    void aSuspendingMainUsesTheContinuationDriverAfterSourceRemoval() throws Exception {
        Path entry = Files.writeString(root.resolve("scheduled.atto"), """
                define class Item as pub let int x; end
                susp fnc later(rebind Item item): int { await process.sleep_async(1); return item.x; }
                fnc start(): Future<int> {
                  let mut Item a = new Item(42);
                  return task<int> { return later(take! a); };
                }
                pub susp fnc main(): int {
                  val int n = await start();
                  return n;
                }
                """);
        Path output = root.resolve("classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        assertTrue(generated.javaSource().contains("CompiledActorGuest.runScalar("));
        assertTrue(generated.javaSource().contains("extends CompiledFrame"));
        assertFalse(generated.javaSource().contains("AsyncRuntime"));
        assertFalse(generated.javaSource().contains("OresTimers"));
        Files.delete(entry);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            var program = loader.loadClass(generated.binaryName());
            assertEquals(42L, program.getMethod("run").invoke(null));
            var run = program.getMethod("run", String[].class);
            for (String arg : java.util.List.of("--single-threaded", "--max-threads-per-space=1", "--mode=single-threaded")) {
                assertEquals(42L, run.invoke(null, (Object) new String[]{arg, "--scheduler-mode=work-stealing"}));
            }
            var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> run.invoke(null, (Object) new String[]{"--max-threads-per-space=2"}));
            assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        }
    }

    private Object run(String name, String source) throws Exception {
        Path entry = Files.writeString(root.resolve(name + ".atto"), source);
        Path output = root.resolve(name + "-classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            return loader.loadClass(generated.binaryName()).getMethod("run").invoke(null);
        }
    }

    @Test
    void aVoidTailCallThatIsNotTakenReturns() throws Exception {
        // The tail loop used to start again when the body fell off its end.
        // A daemon thread, so that a regression cannot hang the test JVM.
        var result = new java.util.concurrent.FutureTask<>(() -> run("voidtail", """
                fnc down(int n): void { if n > 0 do return down(n - 1); fi }
                pub fnc main(): int { down(3); return 7; }
                """));
        Thread guest = new Thread(result);
        guest.setDaemon(true);
        guest.start();
        assertEquals(7L, result.get(30, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test
    void statementsThatCanNeverRunAreCheckedButNotEmitted() throws Exception {
        assertEquals(1L, run("afterreturn", "pub fnc main(): int { return 1; val x = 2; }"));
        assertEquals(3L, run("afterif", """
                fnc pick(int n): int { if n eq 1 do return 1; else return 2; fi  return 30; }
                pub fnc main(): int { return pick(1) + pick(5); }
                """));
        assertEquals(1L, run("afterbreak", """
                pub fnc main(): int {
                  let int t = 0;
                  for (let int i = 0; i < 4; i++) do
                    set t <- t + 1;
                    break;
                    set t <- t + 100;
                  done
                  return t;
                }
                """));
    }

    @Test
    void aDeadSelfTailCallDoesNotMakeALoop() throws Exception {
        assertEquals(5L, run("deadtail", """
                fnc once(int n): int { return n; return once(n); }
                pub fnc main(): int { return once(5); }
                """));
    }

    @Test
    void deadStatementsMustStillBeSupported() {
        // This profile cannot drop an unused result.
        var refusal = assertThrows(IllegalArgumentException.class,
                () -> run("deadunsupported", "pub fnc main(): int { return 1; 1 + 2; }"));
        assertTrue(refusal.getMessage().contains("discarded value"), refusal::toString);
    }

    @Test
    void failedIntegerArithmeticIsCaughtLikeAnyGuestError() throws Exception {
        String min = "-9223372036854775807 - 1", max = "9223372036854775807";
        String[][] cases = {
            {"a + b", "1, 2", max + ", 1", "3"},
            {"a + b", "-1, 2", min + ", -1", "1"},
            {"a - b", "5, 2", min + ", 1", "3"},
            {"a - b", "5, -2", "0, " + min, "7"},
            {"a * b", "5, 2", max + ", 2", "10"},
            {"-a", "-3, 0", min + ", 0", "3"},
        };
        for (int i = 0; i < cases.length; i++) {
            String[] c = cases[i];
            assertEquals(Long.parseLong(c[3]) + 40, run("arithmetic" + i, """
                    fnc f(int a, int b): int { try { return %s; } catch (Error e) { return 40; } }
                    pub fnc main(): int { return f(%s) + f(%s); }
                    """.formatted(c[0], c[1], c[2])), c[0] + " with " + c[2]);
        }
    }

    @Test
    void valuesMoveAndFieldsChangeWithoutOlderMarks() throws Exception {
        String source = """
                define class Cell as pub let int value; end
                define class Box as
                  val mut Array<Cell> cells = new Array<Cell>();
                  let int writes = 0;
                  pub put(rebind Cell cell): void { self.cells.add(take! cell); set self.writes <- self.writes + 1; return; }
                  pub writes_seen(): int { return self.writes; }
                  pub pop(): Option<Cell> { return self.cells.pop(); }
                end
                fnc same(rebind Cell cell): Cell { return cell; }
                fnc made(int value): Cell { val cell = new Cell(value); return cell; }
                fnc bump(mut Cell cell): int { set cell.value <- cell.value + 1; return cell.value; }
                fnc checked(int value): Result<int, String> { if value == 0 do return Err("zero"); fi return Ok(value); }
                pub fnc main(): int {
                  val box = new Box();
                  box.put(same(made(39)));
                  if box.writes_seen() != 1 do return 1; fi
                  if checked(0).is_ok() || checked(1).is_err() do return 2; fi
                  val cell = box.pop().unwrap();
                  return bump(take! cell) + 2;
                }
                """;
        assertEquals(42L, run("unmarked", source));
        var moved = assertThrows(RuntimeException.class, () -> run("unmarkedmoved",
                source.replace("return bump(take! cell) + 2;", "return bump(take! cell) + cell.value;")));
        assertTrue(moved.getMessage().contains("E_MOVED"), moved::toString);
    }

    @Test
    void uncaughtIntegerFailureLeavesTheProgramAsAGuestError() {
        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> run("uncaught", """
                fnc f(int n): int { return 9223372036854775807 + n; }
                pub fnc main(): int { return f(1); }
                """));
        var thrown = assertInstanceOf(dev.oreslang.runtime.GuestOrdinaryThrow.class, failure.getCause());
        assertEquals(dev.oreslang.runtime.GuestErrorValue.arithmeticOverflow().nominalType(), thrown.error().nominalType());
    }
}

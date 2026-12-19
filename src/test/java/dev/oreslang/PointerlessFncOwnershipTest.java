package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

final class PointerlessFncOwnershipTest {

    @Test
    void storedCallbacksBorrowTheirArgumentsWhenInvoked() throws Exception {
        assertEquals("123", run("""
                define class Request as
                  pub val int id = 1;
                end

                define class Registry as
                  val Array<Fnc<void(borrow Request)>> hooks;

                  constructor(Array<Fnc<void(borrow Request)>> hooks) {
                    self.hooks = hooks;
                  }

                  pub dispatch(borrow Request request): void {
                    for (const hook of self.hooks) {
                      hook(request);
                    }
                    return;
                  }
                end

                define class Builder as
                  val Array<Array<Fnc<void(borrow Request)>>> slot;
                  let bool built = false;

                  constructor() {
                    let mut Array<Array<Fnc<void(borrow Request)>>> slot =
                      new Array<Array<Fnc<void(borrow Request)>>>();
                    slot.add(new Array<Fnc<void(borrow Request)>>());
                    self.slot = slot;
                  }

                  pub use(mut self)(Fnc<void(borrow Request)> hook): void {
                    self.slot.get(0).add(hook);
                    return;
                  }

                  pub build(mut self)() -> Option<Registry> {
                    if self.built; then return None; fi
                    self.built = true;
                    val hooks = self.slot.pop().unwrap();
                    return Some(new Registry(hooks));
                  }
                end

                pub routine main(): void {
                  let mut Builder builder = new Builder();
                  builder.use(|request| -> { stdio.stdout.write(request.id); return; });
                  builder.use(|request| -> { stdio.stdout.write(request.id + 1); return; });
                  val registry = builder.build().unwrap();
                  val request = new Request();
                  registry.dispatch(rt borrow request);
                  if !builder.build().is_some(); then
                    stdio.stdout.write(request.id + 2);
                  fi
                  return;
                }
                """));
    }

    @Test
    void firstClassFncCallsTemporarilyReadBorrowNonCopyArguments() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Box as
                  pub let int value = 7;
                end

                fnc ok(): int {
                  let mut Box box = new Box();
                  val Fnc<Box, int> read = |value| -> {
                    return value.value;
                  };
                  val int before = read(box);
                  box.value = 9;
                  val int after = read(box);
                  return before + after;
                }
                """)));
    }

    @Test
    void firstClassFncReadLoanBlocksLaterOwnershipTake() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let int value = 7;
                        end
                        fnc bad(): int {
                          let mut Box box = new Box();
                          val Fnc<Box, Box, int> read = |first, second| -> {
                            return first.value + second.value;
                          };
                          return read(box, rt take box);
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow")
                        || error.getMessage().contains("rt take"), error.getMessage());
    }

    @Test
    void firstClassFncReadLoanEndsBeforeLaterOwnerMove() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Box as
                  pub let int value = 7;
                end
                fnc consume(Box value): void { return; }
                fnc ok(): void {
                  let mut Box box = new Box();
                  val Fnc<Box, int> read = |value| -> { return value.value; };
                  read(box);
                  consume(box);
                  return;
                }
                """)));
    }

    @Test
    void storedRtBorrowBlocksMutationUntilItsScopeEnds() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let int value = 7;
                        end

                        fnc bad(): void {
                          let Box box = new Box();
                          val view = rt borrow box;
                          box.value = 9;
                          stdio.println(view.value);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error.getMessage());
    }

    @Test
    void rtTakeTransfersOwnershipAndInvalidatesTheSourceBinding() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let int value = 7;
                        end

                        fnc bad(): void {
                          let Box box = new Box();
                          val Box moved = rt take box;
                          stdio.println(box.value);
                          stdio.println(moved.value);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("moved"), error.getMessage());
    }

    @Test
    void rtCopyAndRtShareAreSafeForCopyValues() throws Exception {
        String output = run("""
                pub routine main(): void {
                  val int source = 7;
                  val int copied = rt copy source;
                  val int shared = rt share source;
                  stdio.stdout.write(copied + shared);
                  return;
                }
                """);
        assertEquals("14", output);
    }

    @Test
    void moveOnlyCopyAndShareFailClosedUntilTheirFullContractsConverge() {
        IllegalArgumentException copied = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let int value = 7;
                        end

                        fnc bad(): void {
                          let Box box = new Box();
                          val other = rt copy box;
                          stdio.println(other.value);
                          return;
                        }
                        """)));
        assertTrue(copied.getMessage().contains("rt copy"), copied.getMessage());

        IllegalArgumentException shared = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let int value = 7;
                        end

                        fnc bad(): void {
                          let Box box = new Box();
                          val alias = rt share box;
                          stdio.println(alias.value);
                          return;
                        }
                        """)));
        assertTrue(shared.getMessage().contains("rt share"), shared.getMessage());
    }

    @Test
    void groupedBorrowIsNotATupleAndExplicitSingletonUnpacks() throws Exception {
        for (String binding : new String[] {
                "val borrowed = (rt borrow values);",
                "val (borrowed) = tuple (rt borrow values);"}) {
            assertEquals("1", run("""
                    pub routine main(): void {
                      val Array<int> values = new Array<int>();
                      values.add(7);
                      %s
                      stdio.stdout.write(borrowed.size);
                      return;
                    }
                    """.formatted(binding)));
            var error = assertThrows(IllegalArgumentException.class, () ->
                    TypeChecker.check(Parser.parse("""
                    fnc bad(): void {
                      val Array<int> values = new Array<int>();
                      %s
                      values.add(8);
                      stdio.println(borrowed.size);
                      return;
                    }
                    """.formatted(binding))));
            assertTrue(error.getMessage().contains("borrow"), error.getMessage());
        }
    }

    @Test
    void explicitTupleArityAndGroupingHaveDistinctAstNodes() {
        var program = Parser.parse("""
                fnc syntax(): void {
                  val grouped = (rt borrow values);
                  val singleton = tuple (rt borrow values);
                  val empty = tuple ();
                  val pair = tuple (1, 2);
                  return;
                }
                """);
        var function = (dev.oreslang.ast.Ast.FunctionDecl) program.modules().getFirst().declarations().getFirst();
        var grouped = (dev.oreslang.ast.Ast.BindingStmt) function.body().get(0);
        assertInstanceOf(dev.oreslang.ast.Ast.RuntimeCallExpr.class, grouped.initializer());
        for (int i = 1; i <= 3; i++) {
            var binding = (dev.oreslang.ast.Ast.BindingStmt) function.body().get(i);
            var tuple = assertInstanceOf(dev.oreslang.ast.Ast.TupleExpr.class, binding.initializer());
            assertEquals(new int[] {1, 0, 2}[i - 1], tuple.elements().size());
        }
    }

    @Test
    void tupleBorrowCannotEscapeOrSurviveCooperation() {
        for (String operation : new String[] {"return borrowed;", "rt cooperate; return;"}) {
            var error = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                    fnc bad(): %s {
                      val Array<int> values = new Array<int>();
                      val (borrowed) = tuple (rt borrow values);
                      %s
                    }
                    """.formatted(operation.startsWith("return") ? "borrow Array<int>" : "void", operation))));
            assertTrue(error.getMessage().contains("borrow"), error.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                fnc bad(): void {
                  val Array<int> values = new Array<int>();
                  val packed = tuple (rt borrow values);
                  return;
                }
                """)));
    }

    @Test
    void keywordMutableBorrowPreservesExclusiveAccess() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                fnc update(borrow mut Array<int> values): void { values.add(7); return; }
                fnc ok(): void {
                  val Array<int> values = new Array<int>();
                  update(rt mut borrow values);
                  return;
                }
                """)));
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                fnc bad(): void {
                  val Array<int> values = new Array<int>();
                  val first = rt mut borrow values;
                  val second = rt borrow values;
                  first.add(1); // first is still live: the loans overlap
                  return;
                }
                """)));
    }


    @Test
    void structuralCallsReadBorrowImplicitlyAndReleaseAtReturn() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Box as
                  pub let String value = "start";
                end
                fnc inspect(structural Box v): String { return v.value; }
                fnc pair(structural Box a, structural Box b): void { return; }
                fnc ok(): void {
                  let mut Box box = new Box();
                  inspect(box);
                  inspect(rt borrow box);
                  pair(box, box);
                  box.value = "after";
                  return;
                }
                """)));
    }

    @Test
    void structuralParameterCannotMutateView() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let String value = "start";
                        end
                        fnc bad(structural Box v): void {
                          v.value = "changed";
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("read-only"), error.getMessage());
    }

    @Test
    void structuralCallRejectsExplicitTake() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let String value = "start";
                        end
                        fnc inspect(structural Box v): void { return; }
                        fnc bad(): void {
                          let mut Box box = new Box();
                          inspect(rt take box);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("structural view"), error.getMessage());
    }

    @Test
    void structuralCallRejectsMutableBorrow() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let String value = "start";
                        end
                        fnc inspect(structural Box v): void { return; }
                        fnc bad(): void {
                          let mut Box box = new Box();
                          inspect(rt mut borrow box);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("structural view"), error.getMessage());
    }

    @Test
    void structuralReadLoanBlocksLaterMutableArgument() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let String value = "start";
                        end
                        fnc overlap(structural Box a, borrow mut Box b): void { return; }
                        fnc bad(): void {
                          let mut Box box = new Box();
                          overlap(box, rt mut borrow box);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error.getMessage());
    }

    @Test
    void structuralReadLoanBlocksLaterOwnershipMove() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let String value = "start";
                        end
                        fnc overlap(structural Box a, take! Box b): void { return; }
                        fnc bad(): void {
                          let mut Box box = new Box();
                          overlap(box, box);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error.getMessage());
    }

    @Test
    void explicitBorrowReadLoanBlocksLaterMutableArgument() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let String value = "start";
                        end
                        fnc overlap(borrow Box a, borrow mut Box b): void { return; }
                        fnc bad(): void {
                          let mut Box box = new Box();
                          overlap(rt borrow box, rt mut borrow box);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error.getMessage());
    }

    @Test
    void ownedParameterCannotConsumeBorrowedView() {
        assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(Parser.parse("""
                define class Box as
                  pub let String value = "start";
                end
                fnc consume(Box b): void { return; }
                fnc bad(): void {
                  let mut Box box = new Box();
                  consume(rt borrow box);
                  return;
                }
                """)));
    }

    @Test
    void inferredStructCannotBeMutablyBorrowed() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        fnc bad(): void {
                          const z = infer struct{x: "whatever"};
                          val reference = rt mut borrow z;
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("readonly")
                        || error.getMessage().toLowerCase().contains("immutable"), error.getMessage());
    }


    @Test
    void structuralProjectedFieldRetainsRootReadLoanAcrossLaterOwnedArgument() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Inner as
                          pub let String value = "ok";
                        end
                        define class Container as
                          pub let Inner inner = new Inner();
                        end
                        fnc overlap(structural Inner view, take! Container moved): void { return; }
                        fnc bad(): void {
                          let mut Container container = new Container();
                          overlap(container.inner, container);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error.getMessage());
    }

    @Test
    void deeplyProjectedStructuralArgumentCannotAliasLaterMutableBorrow() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Inner as
                          pub let String value = "ok";
                        end
                        define class Middle as
                          pub let Inner inner;
                          constructor(Inner value) { self.inner = value; }
                        end
                        define class Outer as
                          pub let Middle middle;
                          constructor(Middle value) { self.middle = value; }
                        end
                        fnc overlap(structural Inner view, borrow mut Outer other): void { return; }
                        fnc bad(): void {
                          let inner = new Inner();
                          let middle = new Middle(inner);
                          let mut Outer outer = new Outer(middle);
                          overlap(outer.middle.inner, rt mut borrow outer);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error.getMessage());
    }

    @Test
    void structuralProjectedReadLoanEndsAtCallReturn() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Inner as
                  pub let String value = "ok";
                end
                define class Container as
                  pub let Inner inner = new Inner();
                end
                fnc inspect(structural Inner view): String { return view.value; }
                fnc consume(Container value): void { return; }
                fnc ok(): void {
                  let mut Container container = new Container();
                  inspect(container.inner);
                  consume(container);
                  return;
                }
                """)));
    }

    @Test
    void methodReceiverCannotBeMovedByItsOwnOwnedArgument() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let int value = 1;
                          pub combine(take! Box other): int { return self.value; }
                        end
                        fnc bad(): void {
                          let mut Box box = new Box();
                          box.combine(box);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error.getMessage());
    }

    @Test
    void methodReceiverReadLoanRejectsConflictingMutableArgument() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub let int value = 1;
                          pub inspect(borrow mut Box other): int { return self.value; }
                        end
                        fnc bad(): void {
                          let mut Box box = new Box();
                          box.inspect(rt mut borrow box);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error.getMessage());
    }

    @Test
    void methodReceiverReadLoanEndsBeforeSubsequentOwnerMove() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Box as
                  pub let int value = 1;
                  pub inspect(int other): int { return self.value; }
                end
                fnc consume(Box box): void { return; }
                fnc ok(): void {
                  let mut Box box = new Box();
                  box.inspect(2);
                  consume(box);
                  return;
                }
                """)));
    }

    @Test
    void inlineStructuralViewOfInferredStructRunsWithoutMoving() throws Exception {
        String output = run("""
                fnc inspect(structural {x: String} v): String {
                  return v.x;
                }
                pub routine main(): void {
                  const z = infer struct{x: "whatever"};
                  stdio.stdout.write(inspect(z));
                  stdio.stdout.write(z.x);
                  return;
                }
                """);
        assertEquals("whateverwhatever", output);
    }

    @Test
    void nominalStructuralReadAndExplicitBorrowRunWithoutMoving() throws Exception {
        String output = run("""
                define class Box as
                  pub let String value = "start";
                end
                fnc inspect(structural Box v): String {
                  return v.value;
                }
                pub routine main(): void {
                  let mut Box box = new Box();
                  stdio.stdout.write(inspect(box));
                  stdio.stdout.write(inspect(rt borrow box));
                  stdio.stdout.write(box.value);
                  return;
                }
                """);
        assertEquals("startstartstart", output);
    }

    @Test
    void rtCopyRejectsUnresolvedComputedResultRatherThanCopyPlaceholder() {
        // The standalone ownership checker deliberately assigns a permissive
        // placeholder to unknown names. Arithmetic must not upgrade an
        // unknown result into compiler-proven Copy.
        var parsed = assertDoesNotThrow(() -> Parser.parse("""
                fnc invalid(): void {
                  val duplicate = rt copy (unknown_value + 1);
                  return;
                }
                """));
        var rejected = assertThrows(IllegalArgumentException.class,
                () -> dev.oreslang.types.OwnershipChecker.check(parsed));
        assertTrue(rejected.getMessage().contains("statically resolved Copy type"),
                rejected.getMessage());
    }

    @Test
    void rtCopyPreservesResolvedArithmeticAndBooleanScalarValues() {
        var parsed = assertDoesNotThrow(() -> Parser.parse("""
                fnc valid(): int {
                  val int number = rt copy (7 + 5);
                  val bool condition = rt copy (number > 3);
                  if condition; then return number; fi
                  return 0;
                }
                """));
        assertDoesNotThrow(() -> TypeChecker.check(parsed));
    }

    @Test
    void rtTakeComputedArithmeticRequiresTrackedSourcePlace() {
        // Parsing must succeed before the ownership checker denies this
        // explicit transfer. An arithmetic temporary must not silently
        // claim to invalidate either still-live operand.
        for (String operand : new String[] {"first + 1", "-first"}) {
            var parsed = assertDoesNotThrow(() -> Parser.parse("""
                    fnc invalid(): int {
                      val int first = 41;
                      val int moved = rt take (%s);
                      return moved;
                    }
                    """.formatted(operand)));
            var rejected = assertThrows(IllegalArgumentException.class,
                    () -> dev.oreslang.types.OwnershipChecker.check(parsed));
            assertTrue(rejected.getMessage().contains("E_TAKE_UNTRACKED_PLACE"),
                    rejected.getMessage());
        }
    }

    @Test
    void rtTakeStillTransfersFreshConstructorOwnership() {
        // A constructor result is a fresh owned temporary. It has no
        // existing named source binding to invalidate.
        assertDoesNotThrow(() -> dev.oreslang.types.OwnershipChecker.check(Parser.parse("""
                define class Box as
                  pub let int value = 42;
                end
                fnc valid(): int {
                  val Box owner = rt take new Box();
                  return owner.value;
                }
                """)));
    }


    private String run(String code) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (Context context = Context.newBuilder("ores")
                .allowAllAccess(true)
                .out(output)
                .build()) {
            context.eval(Source.newBuilder("ores", code, "pointerless-fnc-ownership.ores").build());
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}

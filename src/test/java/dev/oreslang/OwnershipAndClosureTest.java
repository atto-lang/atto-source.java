package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import java.util.List;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

final class OwnershipAndClosureTest {

    @Test
    void lexicalClosureEscapesAndRetainsMutableCapturedState() throws Exception {
        String output = run("""
                fnc make_counter(): (() => int) {
                  let int count = 0;
                  return || -> {
                    set count <- count + 1;
                    return count;
                  };
                }

                pub routine main(): void {
                  val (() =>int) counter = make_counter();
                  stdio.stdout.write(counter());
                  stdio.stdout.write(counter());
                  return;
                }
                """);
        assertEquals("12", output);
    }

    @Test
    void mutatingParameterNeedsAWritableCallerOwner() {
        // implicit-argument-borrow-v1: change(Bar b) holds an exclusive loan,
        // so it may write b.foo, and a readonly `let` caller cannot lend it.
        String change = """
                define class Bar as
                  pub let String foo = "start";
                end

                fnc change(mut Bar b): void {
                  b.foo = "foobar";
                  return;
                }
                """;
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(change)));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse(change + """
                        fnc caller(): void {
                          let Bar b = new Bar();
                          change(b);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("immutable owner"), error::getMessage);
    }

    @Test
    void declaredExclusiveLoanRequiresExplicitMutableActual() throws Exception {
        String declarations = """
                define class ParityCell as
                  pub let int value = 0;
                end
                fnc change(mut ParityCell cell): void {
                  cell.value = 42;
                  return;
                }
                fnc inspect(ParityCell observed): int {
                  return observed.value;
                }
                """;
        String bare = declarations + """
                pub routine main(): void {
                  let mut ParityCell cell = new ParityCell();
                  change(cell);
                  stdio.stdout.write(cell.value);
                  return;
                }
                """;
        IllegalArgumentException denied = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(bare)));
        assertTrue(denied.getMessage().contains("requires an explicit mutable borrow"),
                denied::getMessage);
        assertEquals("42", run(bare.replace("change(cell);", "change(borrow! cell);")));
        String readOnly = declarations + """
                pub routine main(): void {
                  let ParityCell cell = new ParityCell();
                  val int value = inspect(rt borrow cell);
                  stdio.stdout.write(value + cell.value);
                  return;
                }
                """;
        assertEquals("0", run(readOnly));
    }

    @Test
    void ownedMutParameterMayMutateAndReturnOwnership() throws Exception {
        String output = run("""
                define class Bar as
                  pub let String foo = "start";
                end

                fnc change(Bar mut b): Bar {
                  b.foo = "foobar";
                  return b;
                }

                pub routine main(): void {
                  let Bar b = new Bar();
                  let Bar changed = change(b);
                  stdio.stdout.write(changed.foo);
                  return;
                }
                """);
        assertEquals("foobar", output);
    }

    @Test
    void explicitMutableMethodReceiverMayMutateSelf() throws Exception {
        String output = run("""
                define class Counter as
                  pub let int value = 0;

                  pub bump(mut self Counter)(): void {
                    self.value = self.value + 1;
                    return;
                  }
                end

                pub routine main(): void {
                  let mut Counter counter = new Counter();
                  counter.bump();
                  counter.bump();
                  stdio.stdout.write(counter.value);
                  return;
                }
                """);
        assertEquals("2", output);
    }

    @Test
    void explicitMutableMethodReceiverRejectsImmutableOwner() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse("""
                        define class Counter as
                          pub let int value = 0;

                          pub bump(mut self Counter)(): void {
                            self.value = self.value + 1;
                            return;
                          }
                        end

                        fnc bad(): void {
                          const Counter counter = new Counter();
                          counter.bump();
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("mutable method receiver"));
    }

    @Test
    void mutableBorrowAllowsMutationWithoutMovingOwner() throws Exception {
        String output = run("""
                define class Bar as
                  pub let String foo = "start";
                end

                fnc change(borrow mut Bar b): void {
                  b.foo = "borrowed";
                  return;
                }

                pub routine main(): void {
                  let mut Bar b = new Bar();
                  change(rt mut borrow b);
                  stdio.stdout.write(b.foo);
                  return;
                }
                """);
        assertEquals("borrowed", output);
    }

    @Test
    void immutableBorrowBlocksOverlappingMutableBorrow() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc mutate(borrow mut Bar b): void {
                          b.foo = "changed";
                          return;
                        }

                        fnc bad(): void {
                          let Bar b = new Bar();
                          val borrow Bar read = rt borrow b;
                          mutate(rt mut borrow b);
                          stdio.println(read.foo);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"));
    }

    @Test
    void useAfterMoveIsRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc consume(rebind Bar b): void {
                          return;
                        }

                        fnc bad(): void {
                          let Bar b = new Bar();
                          consume(take! b);
                          stdio.println(b.foo);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("use of moved value 'b'"));
    }

    @Test
    void borrowOfLocalCannotEscapeFunction() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc bad(): borrow Bar {
                          let Bar b = new Bar();
                          return rt borrow b;
                        }
                        """)));
        assertTrue(error.getMessage().contains("outlive"), error::getMessage);
    }

    @Test
    void borrowedParameterCanBeReturned() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Bar as
                  pub let String foo = "start";
                end

                fnc identity(borrow Bar b): borrow Bar {
                  return b;
                }
                """)));
    }


    @Test
    void multipleImmutableBorrowsMayCoexist() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Bar as
                  pub let String foo = "start";
                end

                fnc ok(): void {
                  let Bar b = new Bar();
                  val borrow Bar first = rt borrow b;
                  val borrow Bar second = rt borrow b;
                  stdio.println(first.foo);
                  stdio.println(second.foo);
                  return;
                }
                """)));
    }

    @Test
    void secondMutableBorrowIsRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc bad(): void {
                          let Bar b = new Bar();
                          val borrow mut Bar first = rt mut borrow b;
                          val borrow mut Bar second = rt mut borrow b;
                          stdio.println(first.foo);
                          stdio.println(second.foo);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"));
    }

    @Test
    void moveWhileBorrowedIsRejected() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc consume(rebind Bar b): void { return; }

                        fnc bad(): void {
                          let Bar b = new Bar();
                          val borrow Bar read = rt borrow b;
                          consume(take! b);
                          stdio.println(read.foo);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("cannot move"));
    }

    @Test
    void lexicalScopeEndsStoredBorrow() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Bar as
                  pub let String foo = "start";
                end

                fnc mutate(borrow mut Bar b): void {
                  b.foo = "changed";
                  return;
                }

                fnc ok(): void {
                  let mut Bar b = new Bar();
                  if true; do
                    val borrow Bar read = rt borrow b;
                    stdio.println(read.foo);
                  fi
                  mutate(rt mut borrow b);
                  return;
                }
                """)));
    }


    @Test
    void moveInBothIfBranchesIsAllowedButValueIsMovedAfterJoin() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Bar as
                  pub let String foo = "start";
                end

                fnc consume(rebind Bar b): void { return; }

                fnc ok(bool flag): void {
                  let Bar b = new Bar();
                  if flag; do
                    consume(take! b);
                  else
                    consume(take! b);
                  fi
                  return;
                }
                """)));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc consume(rebind Bar b): void { return; }

                        fnc bad(bool flag): void {
                          let Bar b = new Bar();
                          if flag; do
                            consume(take! b);
                          else
                            consume(take! b);
                          fi
                          stdio.println(b.foo);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("use of moved value 'b'"));
    }

    @Test
    void immutableFieldStaysImmutableEvenThroughMutOwner() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub val String foo = "start";
                        end

                        fnc bad(Bar mut b): void {
                          b.foo = "changed";
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("field 'Bar.foo' is immutable"));
    }

    @Test
    void moveOnlyCaptureTransfersIntoClosure() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub val int value = 7;
                        end

                        fnc bad(): void {
                          let Box box = new Box();
                          val (() => int) read = || -> {
                            return box.value;
                          };
                          stdio.println(box.value);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("use of moved value 'box'"));
    }

    @Test
    void lentNestedLambdaTransitivelyMovesOuterMoveOnlyCapture() {
        for (String outer : List.of("|| : int -> once(|| : int -> box.value)",
                "|| : int -> { return once(|| : int -> { return box.value; }); }")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                    TypeChecker.check(Parser.parse("""
                            define class Box as
                              pub val int value = 7;
                            end

                            fnc once(fnc() => int f): int { return f(); }
                            fnc bad(): void {
                              let Box box = new Box();
                              val (() => int) outer = OUTER;
                              stdio.println(box.value);
                              return;
                            }
                            """.replace("OUTER", outer))), outer);

            assertTrue(error.getMessage().contains("use of moved value 'box'"), error.getMessage());
        }
    }

    @Test
    void nestedExpressionLambdaCannotTakeWhatARepeatedLambdaKeeps() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub val int value = 7;
                        end

                        fnc bad(): void {
                          let Box box = new Box();
                          val (() => (() => int)) outer = || -> || -> box.value;
                          stdio.println(box.value);
                          return;
                        }
                        """)));

        assertTrue(error.getMessage().contains("cannot give away 'box'"), error.getMessage());
    }

    @Test
    void nestedBlockLambdaCannotTakeWhatARepeatedLambdaKeeps() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Box as
                          pub val int value = 7;
                        end

                        fnc bad(): void {
                          let Box box = new Box();
                          val (() => (() => int)) outer = || -> {
                            return || -> {
                              return box.value;
                            };
                          };
                          stdio.println(box.value);
                          return;
                        }
                        """)));

        assertTrue(error.getMessage().contains("cannot give away 'box'"), error.getMessage());
    }

    @Test
    void explicitNlexNestedLambdaDoesNotCreateTransitiveCapture() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        fnc bad(): void {
                          val int outer_value = 7;
                          val (() => (() => int)) outer = || -> nlex || -> outer_value;
                          return;
                        }
                        """)));

        assertTrue(error.getMessage().contains("outer_value")
                || error.getMessage().contains("unknown name"));
    }

    @Test
    void storedBorrowOfLocalCannotEscapeFunction() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc bad(): borrow Bar {
                          let Bar b = new Bar();
                          val borrow Bar view = rt borrow b;
                          return view;
                        }
                        """)));
        assertTrue(error.getMessage().contains("returned borrows")
                || error.getMessage().contains("outlive"), error::getMessage);
    }

    @Test
    void borrowOfOwnedParameterCannotEscapeFunction() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc bad(rebind Bar b): borrow Bar {
                          return rt borrow b;
                        }
                        """)));
        assertTrue(error.getMessage().contains("returned borrows")
                || error.getMessage().contains("outlive"), error::getMessage);
    }

    @Test
    void borrowCannotBeStoredInOwnedArray() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc bad(): void {
                          let Bar b = new Bar();
                          val values = [rt borrow b];
                          stdio.println(values);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().contains("borrowed references cannot be stored"), error::getMessage);
    }

    @Test
    void classFieldCannotHaveBorrowedType() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        define class Holder as
                          pub val borrow Bar value;
                        end
                        """)));
        assertTrue(error.getMessage().contains("cannot store a borrowed reference"), error::getMessage);
    }

    @Test
    void awaitRejectsLiveOrdinaryBorrow() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        async fnc answer(): int {
                          return 42;
                        }

                        async fnc bad(): int {
                          let Bar b = new Bar();
                          val borrow Bar view = rt borrow b;
                          val result = await answer();
                          stdio.println(view.foo);
                          return result;
                        }
                        """)));
        assertTrue(error.getMessage().contains("cannot await while an ordinary borrow is live"), error::getMessage);
    }

    @Test
    void immutableBorrowAliasesDoNotCorruptOwnerBorrowCount() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        define class Bar as
                          pub let String foo = "start";
                        end

                        fnc mutate(borrow mut Bar b): void {
                          b.foo = "changed";
                          return;
                        }

                        fnc bad(): void {
                          let Bar b = new Bar();
                          if true; do
                            val borrow Bar first = rt borrow b;
                            val borrow Bar second = first;
                            stdio.println(second.foo);
                          fi
                          val borrow Bar third = rt borrow b;
                          mutate(rt mut borrow b);
                          stdio.println(third.foo);
                          return;
                        }
                        """)));
        assertTrue(error.getMessage().toLowerCase().contains("borrow"), error::getMessage);
    }

    @Test
    void actorSelfBoundMethodCannotEscapeMailboxTurn() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                TypeChecker.check(Parser.parse("""
                        actor Worker {
                          private helper() : int {
                            return 7;
                          }

                          private leak() : Fnc<int> {
                            return self.helper;
                          }
                        }
                        """)));

        assertTrue(error.getMessage().contains("direct-call-only"), error::getMessage);
    }


    @Test
    void consumingMoveOnlyClassFieldCannotCreateSecondOwner() {
        // A consuming projection does not invalidate the original slot.
        // Preserve the historical fixture as a negative ownership control.
        var parsed = assertDoesNotThrow(() -> Parser.parse("""
                define class Child as
                  pub let String value = "a";
                end

                define class Holder as
                  pub val Child child = new Child();
                end

                fnc ok(): void {
                  val Holder holder = new Holder();
                  val Child alias = holder.child;
                  alias.value = "alias";
                  holder.child.value = "owner";
                  return;
                }
                """));
        var failure = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed));
        assertTrue(failure.getMessage().contains("E_MOVE_UNPROVEN"), failure::getMessage);
    }

    @Test
    void ordinaryStructFieldProjectionIsAReadNotAnImplicitPartialMove() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                fnc seed(): string { return "a"; }

                fnc ok(): void {
                  const Inner initial = infer<Inner> struct{value: seed()};
                  val outer = infer struct{inner: initial};
                  val Inner alias = outer.inner;
                  alias.value = "alias";
                  outer.inner.value = "owner";
                  return;
                }
                """)));
    }

    @Test
    void consumingMoveOnlyIndexedElementCannotCreateSecondOwner() {
        // A consuming projection does not invalidate the original slot.
        // Preserve the historical fixture as a negative ownership control.
        var parsed = assertDoesNotThrow(() -> Parser.parse("""
                fnc seed(): string { return "a"; }

                fnc ok(): void {
                  val items = arr[struct{value: string}{value: seed()}];
                  val alias = items[0];
                  alias.value = "alias";
                  items[0].value = "owner";
                  return;
                }
                """));
        var failure = assertThrows(IllegalArgumentException.class, () -> TypeChecker.check(parsed));
        assertTrue(failure.getMessage().contains("E_MOVE_UNPROVEN"), failure::getMessage);
    }

    @Test
    void nonconsumingNestedClassFieldReadKeepsOwnerUsable() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Child as
                  pub let int value = 41;
                end
                define class Holder as
                  pub val Child child = new Child();
                end
                fnc ok(): int {
                  val Holder holder = new Holder();
                  val int first = holder.child.value;
                  holder.child.value = 1;
                  return first + holder.child.value;
                }
                """)));
    }

    @Test
    void nonconsumingNestedIndexedReadKeepsOwnerUsable() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                fnc ok(): int {
                  val items = arr[struct{value: int}{value: 41}];
                  val int first = items[0].value;
                  items[0].value = 1;
                  return first + items[0].value;
                }
                """)));
    }

    @Test
    void copyFieldAndIndexedElementExtractionRemainLegal() {
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse("""
                define class Numbers as
                  pub val int answer = 42;
                end

                fnc ok(): int {
                  val Numbers numbers = new Numbers();
                  val int from_field = numbers.answer;
                  val values = arr[1, 2, 3];
                  val int from_index = values[1];
                  return from_field + from_index;
                }
                """)));
    }

    private static String run(String program) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, program, "ownership.ores")
                .mimeType(OresLanguage.MIME_TYPE)
                .build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false)
                .out(output)
                .build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}

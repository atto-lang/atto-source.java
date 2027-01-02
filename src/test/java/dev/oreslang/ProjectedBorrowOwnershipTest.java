package dev.oreslang;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** Executable and negative controls for root-tracked, projected loans. */
final class ProjectedBorrowOwnershipTest {
    private static final String TYPES = """
            define class Item as
              pub let int number;
            end

            define class Holder as
              pub let mut List<Item> items;
            end
            """;

    @Test
    void borrowingNestedIndexedValuePreservesSourceOwnership() throws Exception {
        String program = TYPES + """
                fnc inspect(borrow Item item): int { return item.number; }

                fnc value_at(borrow Holder holder, int i): int {
                  val borrow Item view = rt borrow holder.items[i];
                  return inspect(view);
                }

                pub routine main(): void {
                  val List<Item> values = new List<Item>();
                  values.add(new Item(42));
                  val Holder holder = new Holder(values);
                  stdio.stdout.write(value_at(rt borrow holder, 0));
                  stdio.stdout.write(inspect(rt borrow holder.items[0]));
                  return;
                }
                """;
        assertEquals("4242", run(program));
    }

    @Test
    void storedProjectionGuardsEntireOwnerAgainstMove() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(TYPES + """
                        fnc consume(rebind Holder h): void { return; }
                        fnc bad(Holder holder): void {
                          val borrow Item view = rt borrow holder.items[0];
                          consume(take! holder);
                          stdio.stdout.write(view.number);
                          return;
                        }
                        """)));
        assertTrue(failure.getMessage().contains("borrow"), failure.getMessage());
    }

    @Test
    void storedProjectionGuardsOwnerAgainstMutation() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(TYPES + """
                        fnc bad(Holder mut holder): void {
                          val borrow Item view = rt borrow holder.items[0];
                          holder.items.add(new Item(2));
                          stdio.stdout.write(view.number);
                          return;
                        }
                        """)));
        assertTrue(failure.getMessage().contains("borrow"), failure.getMessage());
    }

    @Test
    void cannotReturnProjectionOfOwnedLocal() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(TYPES + """
                        fnc bad(): borrow Item {
                          val List<Item> values = new List<Item>();
                          values.add(new Item(1));
                          return rt borrow values[0];
                        }
                        """)));
        assertTrue(failure.getMessage().contains("outlive")
                || failure.getMessage().contains("returned borrows"), failure.getMessage());
    }

    @Test
    void computedIndexAndTemporaryOwnerStillFailClosed() {
        IllegalArgumentException computed = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(TYPES + """
                        fnc index(): int { return 0; }
                        fnc bad(borrow Holder holder): int {
                          val borrow Item value = rt borrow holder.items[index()];
                          return value.number;
                        }
                        """)));
        assertTrue(computed.getMessage().contains("stable"), computed.getMessage());

        IllegalArgumentException temporary = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(TYPES + """
                        fnc bad(): void {
                          val borrow Item view = rt borrow (new Item(42));
                          stdio.stdout.write(view.number);
                          return;
                        }
                        """)));
        assertTrue(temporary.getMessage().contains("named owner")
                || temporary.getMessage().contains("stable field/index"), temporary.getMessage());
    }

    @Test
    void mutableProjectedLoanUpdatesElementAndReleasesWholeOwner() throws Exception {
        assertEquals("42", run(TYPES + """
                fnc update(mut Holder holder): void {
                  val view = borrow! mut holder.items[0];
                  set view.number <- 42;
                  return;
                }
                pub routine main(): void {
                  val List<Item> values = new List<Item>();
                  values.add(new Item(1));
                  val Holder holder = new Holder(values);
                  update(borrow! holder);
                  stdio.stdout.write(holder.items[0].number);
                  return;
                }
                """));
    }

    @Test
    void mutableProjectedLoanRejectsOwnerReadAndReadonlyIntermediate() {
        IllegalArgumentException overlap = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(TYPES + """
                        fnc bad(Holder mut holder): int {
                          val view = borrow! mut holder.items[0];
                          val int original = holder.items[0].number;
                          return original + view.number;
                        }
                        """)));
        assertTrue(overlap.getMessage().contains("borrow"), overlap.getMessage());
        IllegalArgumentException readonly = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(TYPES.replace("pub let mut List", "pub let List") + """
                        fnc bad(Holder mut holder): int {
                          val view = borrow! mut holder.items[0];
                          return view.number;
                        }
                        """)));
        assertTrue(readonly.getMessage().contains("read-only field"), readonly.getMessage());
    }

    @Test
    void indexedReceiverDoesNotHideReadonlyIntermediateField() {
        String source = """
                define class Item as
                  pub let int number;
                end
                define class Inner as
                  pub let List<Item> locked;
                end
                define class Outer as
                  pub let mut List<Inner> rows;
                end
                fnc bad(Outer mut outer): int {
                  val view = borrow! mut outer.rows[0].locked[0];
                  return view.number;
                }
                """;
        assertNotNull(Parser.parse(source));
        IllegalArgumentException readonly = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(readonly.getMessage().contains("read-only field 'locked'"), readonly.getMessage());
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(
                source.replace("pub let List<Item> locked", "pub let mut List<Item> locked"))));
    }

    @Test
    void actorOwnedProjectionCannotEscapeThroughBorrowReturn() {
        String source = """
                define serial actor Worker as
                  state { let int value = 1; }
                  peek(): borrow int { return borrow! self.value; }
                  receive(ActorMail<int> mail): void { return; }
                end
                """;
        assertNotNull(Parser.parse(source));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(failure.getMessage().contains("E_SEALED"), failure.getMessage());
    }

    @Test
    void lexicalProjectionBorrowCannotCrossAwait() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(TYPES + """
                        async fnc answer(): int { return 42; }
                        async fnc bad(borrow Holder holder): int {
                          val borrow Item view = rt borrow holder.items[0];
                          val int result = await answer();
                          return view.number + result;
                        }
                        """)));
        assertTrue(failure.getMessage().contains("borrow"), failure.getMessage());
    }

    private static String run(String code) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Source source = Source.newBuilder(OresLanguage.ID, code, "projected-borrow.ores")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).out(output).build()) {
            context.eval(source);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}

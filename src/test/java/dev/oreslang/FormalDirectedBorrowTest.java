package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.parser.Parser;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FormalDirectedBorrowTest {
    private static final String TYPES = """
            define class LoanCell as
              pub let int total = 1;
            end
            fnc bump(mut LoanCell cell): void {
              set cell.total <- cell.total + 41;
              return;
            }
            fnc read(LoanCell cell): int { return cell.total; }
            """;

    private static String guest(String rows) {
        return TYPES + "pub fnc main(): int { val cell = new LoanCell(); " + rows + " return cell.total; }";
    }

    private static void execute(String program) throws Exception {
        assertNotNull(OresCompiler.parseAndTypeCheck(program));
        try (var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42, context.eval(Source.newBuilder(OresLanguage.ID, program, "loans.atto").build()).asInt());
        }
    }

    private static void reject(String program, String expected) {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains(expected), failure::getMessage);
    }

    @Test void loanEndsAfterReturnAndOwnerObservesTheWrite() throws Exception {
        execute(guest("bump(borrow! cell); val n = read(borrow! cell);"));
    }

    @Test void anImplicitReadEndsBeforeTheFollowingTransfer() throws Exception {
        String program = TYPES + """
                fnc keep(LoanCell row, bool matched): bool {
                  return !matched || row.total == 1;
                }
                fnc encode(rebind LoanCell row): int { return row.total + 41; }
                pub fnc main(): int {
                  val row = new LoanCell();
                  if keep(row, true) do return encode(take! row); fi
                  return 0;
                }
                """;
        execute(program);
        execute(program.replace("keep(row,", "keep(borrow! row,"));
        reject(program.replace("return encode(take! row);",
                "val result = encode(take! row); return row.total;"), "E_MOVED");
    }

    @Test void parametricLoansWriteThroughTheOriginalOwner() throws Exception {
        execute("""
                fnc add(mut Array<int> items): void { items.add(42); return; }
                pub fnc main(): int {
                  val items = new Array<int>();
                  add(borrow! items);
                  return items.get_copy(0).unwrap();
                }
                """);
    }

    @Test void mutIsNotACallSiteOperator() {
        reject(guest("bump(mut cell);"), "E_CALLSITE_MUT_REQUIRES_BORROW");
        reject(guest("bump(cell);"), "requires an explicit mutable borrow");
    }

    @Test void cannotUpgradeAnIncomingReadLoan() {
        var text = TYPES + "fnc bad(LoanCell input): void { bump(borrow! input); return; }";
        assertNotNull(Parser.parse(text));
        reject(text, "E_BORROW");
    }

    @Test void cannotUseAReadAliasAsWritable() {
        var text = guest("val view = borrow! cell; bump(borrow! view);");
        assertNotNull(Parser.parse(text));
        reject(text, "E_BORROW");
    }

    @Test void exclusiveLoanSpansLaterArgumentEvaluation() {
        var extra = "fnc pair(mut LoanCell left, LoanCell right): void { set left.total <- right.total; return; }";
        var text = extra + guest("pair(borrow! cell, borrow! cell);");
        assertNotNull(Parser.parse(text));
        reject(text, "E_BORROW");
    }

    @Test void aReadFormalCannotBecomeAnOwnedResultEvenWhenUncalled() {
        for (String result : new String[]{"arg", "take! arg"}) {
            String source = TYPES + "fnc leak(LoanCell arg): LoanCell { return " + result + "; }";
            reject(source, "E_BORROW");
            reject(source + "pub fnc main(): int { val item = new LoanCell(); return leak(item).total; }", "E_BORROW");
        }
    }

    @Test void anOwnedDestinationDoesNotUpgradeItsCaller() {
        String declarations = TYPES + "fnc eat(rebind LoanCell cell): int { val kept = take! cell; return kept.total; }";
        reject(declarations + "fnc bad(LoanCell input): int { return eat(take! input); }", "E_BORROW");
        reject(declarations + "fnc bad(LoanCell input): int { return eat(input); }", "E_OWNERSHIP");
    }

    @Test void neitherWriteNorForwardingCanGrantExclusiveAuthority() {
        reject(TYPES + "fnc bad(LoanCell input): void { set input.total <- 42; return; }", "E_MUTABILITY");
        reject(TYPES + "fnc bad(LoanCell input): void { bump(borrow! input); return; }", "E_BORROW");
    }

    @Test void explicitOwnershipSurvivesAForwardingCall() throws Exception {
        execute(TYPES + """
                fnc move_out(rebind LoanCell item): LoanCell { return take! item; }
                pub fnc main(): int {
                  val item = new LoanCell();
                  val detached = move_out(take! item);
                  return detached.total + 41;
                }
                """);
    }

    @Test void readConstructorMayDetachAScalarButNeverRetainAClassLoan() throws Exception {
        execute(TYPES + """
                define class Snapshot as
                  pub val int number;
                  constructor(borrow LoanCell cell) { self.number = cell.total; }
                end
                pub fnc main(): int {
                  val cell = new LoanCell();
                  val snapshot = new Snapshot(borrow! cell);
                  bump(borrow! cell);
                  return cell.total + snapshot.number - 1;
                }
                """);
        reject(TYPES + """
                define class Leaked as
                  pub val LoanCell retained;
                  constructor(borrow LoanCell cell) { self.retained = cell; }
                end
                pub fnc main(): int {
                  val cell = new LoanCell();
                  val leaked = new Leaked(borrow! cell);
                  return leaked.retained.total;
                }
                """, "assignment to retained has type Borrow");
    }

    @Test void primitiveGetKeepsItsRootBorrowedUntilTheIndexIsEvaluated() throws Exception {
        execute("""
                fnc read(Array<int> values): int {
                  let int sum = 0;
                  set sum <- values.get(0);
                  return sum;
                }
                pub fnc main(): int {
                  val Array<int> values = Array.of(20, 22);
                  let int result = 0;
                  set result <- values.get(1);
                  return result + read(values);
                }
                """);
        reject("""
                fnc consume(rebind Array<int> values): int { return 0; }
                pub fnc main(): int {
                  val Array<int> values = Array.of(42);
                  return values.get(consume(take! values));
                }
                """, "E_BORROW");
    }

    @Test void anUnrootedProjectionOrTransferCannotBeLent() {
        reject(TYPES + """
                define class Envelope as pub val LoanCell item; end
                fnc create(): Envelope { return new Envelope(new LoanCell()); }
                pub fnc main(): int { return read(create().item); }
                """, "E_BORROW_AMBIGUOUS");
        reject(guest("val previous = read(take! cell);"), "E_BORROW");
    }
}

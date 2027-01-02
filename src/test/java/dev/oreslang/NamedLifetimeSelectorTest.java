package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class NamedLifetimeSelectorTest {
    @TempDir Path directory;
    private static final String RECORD = "define class Item as pub val int value; end\n";
    private static final String SELECT = """
            fnc prefer<lt! a>(bool first, Borrow<Item, lt=a> left, Borrow<Item, lt=a> right) -> Borrow<Item, lt=a> {
              if first do return left; fi
              return right;
            }
            """;
    private static final String LEFT = """
            fnc prefer<lt! a, lt! b>(bool first, Borrow<Item, lt=a> left, Borrow<Item, lt=b> right) -> Borrow<Item, lt=a> {
              return left;
            }
            """;
    private static final String ROOT = "pub fnc main() -> int { val x = new Item(17); val y = new Item(25); ";
    private static final String CONTROL = ROOT + "return prefer(true, x, y).value + prefer(false, x, y).value; }";

    private void executes(String source, int expected) throws Exception {
        Path path = directory.resolve("main.atto");
        Files.writeString(path, source);
        LinkedProgramRunner.validate(path, Map.of());
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(expected, LinkedProgramRunner.runWithExitStatus(path, IsolatePolicy.developer(),
                ExecutionProfile.serverJit(), out, err).exitStatus(), err.toString());
    }

    private static void rejects(String source, String code) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source), source);
        assertTrue(error.getMessage().contains(code), error::getMessage);
    }

    @Test void sameRegionSelectorReadsBothPathOriginsAndRetiresLoans() throws Exception {
        executes(RECORD + SELECT + CONTROL, 42);
        executes(RECORD + SELECT + ROOT + "val n = prefer(false, x, y).value; "
                + "val moved = take! x; return n + moved.value; }", 42);
        executes(RECORD + SELECT + "pub fnc main() -> int { val x = new Item(21); "
                + "return prefer(true, x, x).value + prefer(false, x, x).value; }", 42);
    }

    @Test void distinctRegionsAndLongMarkerRetainTheDeclaredOrigin() throws Exception {
        executes(RECORD + LEFT + CONTROL, 34);
        executes(RECORD + LEFT.replace("lt!", "lifetime!") + ROOT
                + "return prefer(true, x, y).value + prefer(true, y, x).value; }", 42);
    }

    @Test void originAndBinderMismatchesRejectBeforeExecution() {
        rejects(RECORD + LEFT.replace("return left;", "return right;") + CONTROL, "E_LIFETIME");
        rejects(RECORD + LEFT.replace("return left;", "if first do return left; fi return right;") + CONTROL, "E_LIFETIME");
        rejects(RECORD + SELECT.replace("<lt! a>", "<lt! a, lt! a>") + CONTROL, "E_LIFETIME");
        rejects(RECORD + SELECT.replace("lt=a", "lt=missing") + CONTROL, "E_LIFETIME");
        rejects(RECORD + SELECT.replace("lt=a", "a") + CONTROL, "E_SYNTAX");
        rejects(RECORD + SELECT.replace("lt!", "lt !") + CONTROL, "E_LIFETIME");
        rejects(RECORD + SELECT.replace("lt! a", "lt!a") + CONTROL, "E_LIFETIME");
        rejects(RECORD + SELECT.replace("<lt! a>", "") + CONTROL, "E_LIFETIME");
        rejects(RECORD + SELECT.replace("fnc prefer", "pub fnc prefer") + CONTROL, "E_LIFETIME");
        rejects(RECORD + SELECT.replace("return right;", "return new Item(42);") + CONTROL, "E_LIFETIME");
    }

    @Test void lifetimeBinderNeedsAsciiWhitespaceBeforeAnyComment() throws Exception {
        for (String keyword : new String[] {"lt!", "lifetime!"}) {
            for (String separator : new String[] {"", "/*separator*/", "/*separator*/ ", "//separator\n"}) {
                String source = RECORD + SELECT.replace("lt! a", keyword + separator + "a") + CONTROL;
                rejects(source, "E_LIFETIME");
                var strict = assertThrows(IllegalArgumentException.class,
                        () -> OresCompiler.parseAndTypeCheckStrictAtto(source));
                assertTrue(strict.getMessage().contains("E_LIFETIME"), strict::getMessage);
            }
            for (String separator : new String[] {" /*separator*/", "\t/*separator*/", "\n/*separator*/", " //separator\n"}) {
                String source = RECORD + SELECT.replace("lt! a", keyword + separator + "a") + CONTROL;
                assertDoesNotThrow(() -> OresCompiler.parseAndTypeCheckStrictAtto(source));
                executes(source, 42);
            }
        }
    }

    @Test void mixedTypeAndRegionBindersTrackSeparateInstantiations() throws Exception {
        String data = """
                define class Left as pub let int value = 17; end
                define class Right as pub let int value = 25; end
                """;
        String identity = "fnc id<T, lt! a>(Borrow<T, lt=a> x): Borrow<T, lt=a> { return x; }";
        String main = "pub fnc main(): int { val x = new Left(); val y = new Right(); ";
        for (String selector : new String[] {identity, identity.replace("lt!", "lifetime!")}) {
            executes(data + selector + main + "val a = id(x); val b = id(y); return a.value + b.value; }", 42);
            rejects(data + selector + main + "val a = id(x); val z = take! x; return a.value; }", "E_BORROW");
            rejects(data + selector + main + "val a = id(x); set x.value <- 1; return a.value; }", "E_BORROW");
            executes(data + selector + main + "val a = id(x); val n = a.value; val z = take! x; return n + y.value; }", 42);
        }
    }

    @Test void onlyTheReturnedOriginRemainsBorrowedAfterTheCall() throws Exception {
        String right = LEFT.replace("lt=a> {", "lt=b> {").replace("return left;", "return right;");
        executes(RECORD + right + ROOT + "val v = prefer(true, x, y); val a = take! x; return v.value + a.value; }", 42);
        rejects(RECORD + right + ROOT + "val v = prefer(true, x, y); val b = take! y; return v.value; }", "E_BORROW");
    }

    @Test void aReadOfARebindableFieldCannotAuthorizeMutation() throws Exception {
        String mutable = RECORD.replace("pub val", "pub let");
        executes(mutable + SELECT + CONTROL, 42);
        rejects(mutable + LEFT + ROOT + "val v = prefer(true, x, y); set v.value <- 9; return v.value; }", "E_MUTABILITY");
    }

    @Test void aReceiverLoanRetainsItsOwnerThroughLastUse() throws Exception {
        String source = RECORD + """
                define class Holder as
                  pub let Item child;
                  pub view(): Borrow<Item> { return self.child; }
                end
                pub fnc main(): int {
                  val owner = new Holder(new Item(21));
                  val v = owner.view();
                """;
        executes(source + "val n = v.value; val moved = take! owner; return n + moved.child.value; }", 42);
        rejects(source + "val moved = take! owner; return v.value; }", "E_BORROW");
    }

    @Test void selectionDoesNotPermitRetainedLoansTemporaryOrMovedOwners() {
        rejects(RECORD + SELECT + ROOT + "val escaped = prefer(true, x, y); return escaped.value; }", "E_LIFETIME");
        rejects(RECORD + SELECT + ROOT + "return prefer(true, new Item(17), y).value; }", "E_LIFETIME");
        rejects(RECORD + SELECT + ROOT + "val moved = take! x; return prefer(true, x, y).value; }", "E_MOVED");
        rejects(RECORD + SELECT + ROOT + "const view = borrow! x; return prefer(true, view, y).value; }", "E_LIFETIME");
        rejects(RECORD + SELECT + ROOT + "prefer(true, x, y).value = 9; return 0; }", "E_LIFETIME");
        rejects(RECORD.replace("pub val", "pub let") + SELECT + ROOT
                + "prefer(false, x, y).value = 9; return 0; }", "E_LIFETIME");
    }
}

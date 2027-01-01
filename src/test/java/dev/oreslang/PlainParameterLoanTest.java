package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A plain parameter whose body only reads is a loan, so it replaces `borrow! T x` for every type. */
final class PlainParameterLoanTest {
    private static final String TYPES = """
            define class Cell as pub let int total = 21; end
            define class Box<T> as pub val T v; constructor(rebind T x) { self.v = take! x; } end
            fnc keep(rebind Cell cell): int { val kept = take! cell; return kept.total; }
            fnc look(Cell cell): int { return cell.total; }
            """;

    private static String program(String type, String make, String body) {
        return TYPES + "fnc read(" + type + " p): int { " + body + " }\n"
                + "pub fnc main(): int { " + make + " val first = read(borrow! x); return first + read(x); }";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Array<Cell>          | val x = new Array<Cell>(); x.add(new Cell());       | let int a = 0; for (const r of p) { set a <- a + r.total; } return a;
            Array<Cell>          | val x = new Array<Cell>(); x.add(new Cell());       | let int a = 0; for (const r of p) { set a <- a + look(r); } return a;
            Array<Cell>          | val x = new Array<Cell>(); x.add(new Cell());       | return p[0].total;
            Array<Cell>          | val x = new Array<Cell>(); x.add(new Cell());       | return p.size * 21;
            Option<Cell>         | val Option<Cell> x = Some(new Cell());              | if p.is_some() do return 21; fi return 0;
            Option<int>          | val Option<int> x = Some(1);                        | if p.is_some() do return 21; fi return 0;
            Result<Cell, String> | val Result<Cell, String> x = Ok(new Cell());        | if p.is_ok() do return 21; fi return 0;
            { a: int, b: int }   | val x = { a: 21, b: 2 };                            | return p.a;
            (int, Cell)          | val x = (21, new Cell());                           | return p[0];
            Box<int>             | val x = new Box<int>(21);                           | return p.v;
            Box<Cell>            | val x = new Box<Cell>(new Cell());                  | return p.v.total;
            Bytes                | val x = Bytes.from_string("123456789012345678901"); | return p.size();
            """)
    void aReadOnlyBodyLeavesTheValueWithItsCaller(String type, String make, String body) {
        String source = program(type, make, body);
        OresCompiler.parseAndTypeCheck(source);
        try (Context context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
            assertEquals(42, context.eval(Source.create(OresLanguage.ID, source)).asInt());
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Array<Cell>  | val x = new Array<Cell>(); x.add(new Cell()); | for (const r of p) { return keep(take! r); } return 0;
            Array<Cell>  | val x = new Array<Cell>(); x.add(new Cell()); | p.add(new Cell()); return 21;
            Array<Cell>  | val x = new Array<Cell>(); x.add(new Cell()); | val q = take! p; return q.size;
            Option<Cell> | val Option<Cell> x = Some(new Cell());        | return keep((take! p).unwrap());
            (int, Cell)  | val x = (21, new Cell());                     | val q = take! p; return q[0];
            Box<Cell>    | val x = new Box<Cell>(new Cell());            | val q = take! p; return q.v.total;
            """)
    void aBodyThatKeepsOrWritesCannotBorrow(String type, String make, String body) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(program(type, make, body)));
        assertTrue(failure.getMessage().matches("(?s).*E_(BORROW|MUTABILITY|MOVED).*"), failure::getMessage);
    }

    /** Lending a container that holds a loan would hide how long that loan lasts. */
    @Test
    void aContainerThatHoldsALoanIsNotLentOn() {
        assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                fnc consume(Option<borrow int> value): void { return; }
                fnc bad(Option<borrow int> borrowed): void { consume(borrowed); return; }
                """));
    }

    /** The refusal of `take! (int, Cell) p` tells the author to write this form. */
    @Test
    void aRebindParameterMayBeATupleOrARecord() {
        OresCompiler.parseAndTypeCheck("""
                define class Cell as pub let int total = 1; end
                fnc pair(rebind (int, Cell) p): int { return p[0]; }
                fnc box(rebind { a: int, cell: Cell } p): int { return p.a; }
                pub fnc main(): int {
                  val x = (1, new Cell());
                  val y = { a: 2, cell: new Cell() };
                  return pair(take! x) + box(take! y);
                }
                """);
    }

    /** atto-spec decision 2026-12-31: a plain parameter never receives ownership. */
    @Test
    void aCallerCannotGiveAValueToAPlainParameterThatOnlyReadsIt() {
        var refused = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck("""
                define class Cell as pub let int total = 1; end
                fnc has(Option<Cell> p): bool { return p.is_some(); }
                pub fnc main(): int {
                  val Option<Cell> x = Some(new Cell());
                  val first = has(take! x);
                  return 0;
                }
                """));
        assertTrue(refused.getMessage().contains("cannot transfer an owner to a read parameter"), refused::getMessage);
    }

    /** The override keeps its argument, so a call through the base class may not lend it. */
    @Test
    void anOverrideThatKeepsItsArgumentWithdrawsTheLoan() {
        var failure = assertThrows(IllegalArgumentException.class, () -> OresCompiler.parseAndTypeCheck(TYPES + """
                define class Base as pub read(Array<Cell> p): int { return p.size; } end
                define class Taker extends Base as
                  pub override read(Array<Cell> p): int { val q = take! p; return q.size; }
                end
                fnc use(Base b): int {
                  val x = new Array<Cell>();
                  val n = b.read(borrow! x);
                  return n + x.size;
                }
                pub fnc main(): int { return use(new Taker()); }
                """));
        assertTrue(failure.getMessage().contains("E_BORROW"), failure::getMessage);
    }
}

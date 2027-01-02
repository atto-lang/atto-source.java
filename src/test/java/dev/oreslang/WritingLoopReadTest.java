package dev.oreslang;

import static org.junit.jupiter.api.Assertions.*;

import dev.oreslang.parser.Parser;
import dev.oreslang.types.OwnershipChecker;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** A loop that lends each element for writing is the only way to the array until it ends. */
final class WritingLoopReadTest {
    private static void check(String loop) {
        OwnershipChecker.check(Parser.parse("""
                define class Row as
                  pub let int n;
                  constructor(int n) { self.n = n; }
                  pub add(int by): void { self.n = self.n + by; return; }
                end
                define class Bag as
                  pub let mut Array<Row> rows;
                  pub let mut Array<Row> others;
                  pub let int k;
                  constructor() { self.rows = new Array<Row>(); self.others = new Array<Row>(); self.k = 1; }
                  pub total(): int { return self.rows.size; }
                  pub go(mut self)(): void { SELF return; }
                end
                fnc go(mut Array<Row> rows, Array<Row> others): void { ROWS return; }
                """.replace(loop.contains("self.") ? "SELF" : "ROWS", loop).replace("SELF", "").replace("ROWS", "")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "for (borrow! mut r of rows) { r.add(rows[0].n); }",
        "for (borrow! mut r of rows) { r.add(rows.size); }",
        "for (borrow! mut r of rows) { val int k = rows[0].n; r.add(k); }",
        "for (borrow! mut r of rows) { for (const other of rows) { r.add(other.n); } }",
        "for (borrow! mut r of self.rows) { r.add(self.rows[0].n); }",
        "for (borrow! mut r of self.rows) { r.add(self.total()); }",
    })
    void theArrayIsNotReadByAnotherWay(String loop) {
        var error = assertThrows(IllegalArgumentException.class, () -> check(loop));
        assertTrue(error.getMessage().contains("E_BORROW"), error::getMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "for (borrow! mut r of rows) { val int n = r.n; r.add(n); }",
        "for (borrow! mut r of rows) { r.add(others[0].n + others.size); }",
        "for (borrow! mut r of rows) { r.add(1); } val int k = rows[0].n;",
        "for (const r of rows) { val int k = r.n + rows[0].n + rows.size; }",
        "for (borrow! mut r of self.rows) { r.add(self.k + self.others.size); }",
    })
    void otherReadsStayLegal(String loop) {
        assertDoesNotThrow(() -> check(loop));
    }
}

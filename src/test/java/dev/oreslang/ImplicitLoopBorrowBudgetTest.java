package dev.oreslang;
import dev.oreslang.compiler.OresCompiler;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
final class ImplicitLoopBorrowBudgetTest {
    @Test void unannotatedAwaitAndTransitiveCallsCannotHideSourceTaskEffects() {
        String base = """
                fnc one(): Future<int> { return task { return 1; }; }
                susp fnc hidden(): int { return await one(); }
                susp fnc transit(): int { return hidden(); }
                fnc read(borrow struct{value: int} data, int n): int { return data.value + n; }
                """;
        for (String call : new String[]{"hidden()", "transit()"}) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> OresCompiler.parseAndTypeCheck(base + "susp fnc bad(): void { val data=struct{value:int}{value:7}; read(rt borrow data, " + call + "); return; }"));
            assertTrue(error.getMessage().contains("E_LOAN_SUSPEND"), error.getMessage());
        }
        var error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(base + "susp fnc bad(): void { val data=struct{value:int}{value:7}; val view=rt borrow data; for(let i=0;i<2000;set i <- i+1) { stdio.println(view.value); } transit(); return; }"));
        assertTrue(error.getMessage().contains("E_LOAN_SUSPEND"), error.getMessage());
        error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(base + "susp fnc bad(): void { val data=struct{value:int}{value:7}; val view=rt borrow data; transit(); stdio.println(view.value); return; }"));
        assertTrue(error.getMessage().contains("cannot suspends call transit"), error.getMessage());
        error = assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(base + "fnc unmarked(): void { transit(); return; }"));
        assertTrue(error.getMessage().contains("requires an async or suspends caller"), error.getMessage());
    }
}

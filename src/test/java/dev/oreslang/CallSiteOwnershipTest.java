package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CallSiteOwnershipTest {
    @Test void rejectsOperatorsInDeclarations() {
        for (String op : new String[]{"borrow!", "take!", "share!", "copy!", "move!", "copy!!"}) {
            for (String template : new String[]{
                    "fnc f(%s Box b): void { return; }",
                    "fnc f(b: %s Box): void { return; }",
                    "pub define class C as pub constructor(%s Box b) {} end",
                    "define interface I as handle(int i,\n %s Box b): bool; end"}) {
                String source = template.formatted(op);
                var failure = assertThrows(IllegalArgumentException.class,
                        () -> Parser.checkParameterSyntax(source), source);
                assertTrue(failure.getMessage().contains("E_OWNERSHIP_FORMAL"), failure::getMessage);
            }
        }
    }

    @Test void acceptsParameterModesAndExpressionOperators() {
        Parser.checkParameterSyntax("""
            fnc f(Box a, mut Box b, rebind int n, rebind mut Box c): void {
              read(borrow! a);
              write(borrow! b);
              pass(take! c);
              return;
            }
            """);
        assertDoesNotThrow(() -> Parser.parse("fnc f(take! Box x): void { return; }"));
    }
}

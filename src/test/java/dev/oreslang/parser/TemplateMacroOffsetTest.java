package dev.oreslang.parser;

import dev.oreslang.ast.Ast;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TemplateMacroOffsetTest {
    @Test
    void reparsedInterpolationDoesNotClaimOuterSnapshotOffset() {
        var invocation = assertInstanceOf(Ast.MacroInvocationExpr.class,
                Parser.parseInterpolatedExpression("expand! literal(const 42)"));
        assertEquals(Token.UNKNOWN_OFFSET, invocation.site().utf16Offset());
    }
}

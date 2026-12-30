package dev.oreslang;

import dev.oreslang.parser.ActorLifecyclePreview;
import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ActorLifecyclePreviewTest {
    @Test void exactStatement() {
        assertEquals(new ActorLifecyclePreview.Syntax("snapshot", "checkpoint", "actor", null),
                ActorLifecyclePreview.parse("const snapshot = checkpoint! actor;"));
        assertEquals(new ActorLifecyclePreview.Syntax(null, "migrate", "actor", "destination"),
                ActorLifecyclePreview.parse("migrate! actor, destination;"));
        for (String s : new String[]{"migrate! x;", "resume! a; resume! b;", "restore! actor;",
                "hibernate ! x;", "suspend!(x);", "const x = fork! (s);", "terminate! x, y;"}) {
            assertThrows(IllegalArgumentException.class, () -> ActorLifecyclePreview.parse(s), s);
        }
    }

    @Test void comparisons() {
        for (String op : new String[]{"checkpoint","fork","migrate","hibernate","restore","suspend","resume","terminate"}) {
            assertEquals(Token.Type.NEQ, new Lexer(op + "!eq x").scan().get(1).type());
            assertEquals(Token.Type.BANG_EQUAL, new Lexer(op + "!=x").scan().get(1).type());
            assertThrows(IllegalArgumentException.class, () -> new Lexer(op + "!eqx").scan());
        }
    }
}

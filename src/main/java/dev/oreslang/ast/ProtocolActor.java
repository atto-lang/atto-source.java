package dev.oreslang.ast;

import java.util.ArrayList;
import java.util.List;

/** Internal marker retained after protocol types are erased to ordinary actor references. */
public final class ProtocolActor {
    private ProtocolActor() { }
    private static final String SESSION = "$UnaryProtocolSession";

    public static List<Ast.Annotation> mark(List<Ast.Annotation> annotations) {
        var marked = new ArrayList<>(annotations);
        marked.add(new Ast.Annotation(SESSION, List.of()));
        return List.copyOf(marked);
    }

    public static boolean isSession(Ast.ClassDecl actor) {
        return actor.annotations().stream().anyMatch(a -> a.name().equals(SESSION));
    }
}

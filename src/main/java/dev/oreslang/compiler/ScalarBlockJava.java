package dev.oreslang.compiler;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import static dev.oreslang.compiler.ScalarBlockMir.*;

/** Closed JVM guest. Generate static methods only from verified blocks, never source names. */
final class ScalarBlockJava {
    private ScalarBlockJava() {}

    static String emit(List<Block> blocks) {
        verify(blocks, 1);
        var out = new StringBuilder("public final class AttoGuest {\n"
                + "public static long run(long x) { return b0(x); }\n");
        for (int id = 0; id < blocks.size(); id++) {
            var block = blocks.get(id);
            out.append("private static long b").append(id).append("(")
               .append(IntStream.range(0, block.arity()).mapToObj(i -> "long v" + i)
                       .collect(Collectors.joining(", "))).append(") {\n");
            int next = block.arity();
            for (var a : block.instructions()) {
                String fn = switch (a.op()) {
                    case ADD -> "addExact";
                    case SUB -> "subtractExact";
                    case MUL -> "multiplyExact";
                };
                out.append("long v").append(next++).append(" = Math.").append(fn)
                   .append("(").append(value(a.left())).append(", ").append(value(a.right())).append(");\n");
            }
            out.append("return ");
            switch (block.terminal()) {
                case Return r -> out.append(value(r.value()));
                case Jump j -> out.append(call(j.edge()));
                case Branch b -> {
                    String op = switch (b.compare()) {
                        case EQ -> "=="; case NE -> "!="; case LT -> "<";
                        case LE -> "<="; case GT -> ">"; case GE -> ">=";
                    };
                    out.append(value(b.left())).append(op).append(value(b.right()))
                       .append(" ? ").append(call(b.yes())).append(" : ").append(call(b.no()));
                }
            }
            out.append(";\n}\n");
        }
        return out.append("}\n").toString();
    }

    private static String value(Value v) {
        return switch (v) {
            case Ref r -> "v" + r.index();
            case Literal l -> l.value() + "L";
        };
    }

    private static String call(Edge edge) {
        return "b" + edge.target() + "(" + edge.arguments().stream()
                .map(ScalarBlockJava::value).collect(Collectors.joining(", ")) + ")";
    }
}

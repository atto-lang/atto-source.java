package dev.oreslang.compiler;

import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.List;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Kind;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Node;

/** Checked AST projection for a deliberately small structured subset.
 * Conditional lexical catch candidates only; no dynamic matching, recovery,
 * implicit-effect, cleanup or lowering completeness.
 * Unknown statements stop the modeled route rather than inventing success.
 */
final class CheckedPathProjectionV1 {
    private final List<Node> reverse = new ArrayList<>();
    private int edges;
    private final java.util.Map<Integer,String> constructorHints = new java.util.HashMap<>();
    record Projection(List<Node> nodes, java.util.Map<Integer,String> hints) {}

    static String emit(List<Ast.Stmt> body, String parentCalls, int module,
            int declaration, ExceptionalPathSidecarV1.Boundary boundary) {
        return ExceptionalPathSidecarV1.encode(parentCalls, module, declaration, boundary, project(body).nodes());
    }

    static Projection project(List<Ast.Stmt> body) {
        var p = new CheckedPathProjectionV1();
        int unknownExit = p.add(Kind.GAP);
        int outerThrow = p.add(Kind.PROPAGATE);
        int root = p.sequence(body, unknownExit, outerThrow, 0);
        // Renumber only reachable nodes, deterministically in BFS order.
        // The entry is node zero; all successors are sorted in wire order.
        var order = new ArrayList<Integer>();
        var ids = new int[p.reverse.size()];
        java.util.Arrays.fill(ids, -1);
        order.add(root);
        ids[root] = 0;
        for (int i = 0; i < order.size(); i++) {
            for (int target : p.reverse.get(order.get(i)).targets()) {
                if (ids[target] < 0) {
                    ids[target] = order.size();
                    order.add(target);
                }
            }
        }
        var nodes = order.stream().map(old -> {
            var n = p.reverse.get(old);
            return new Node(n.kind(), n.targets().stream().map(t -> ids[t]).sorted().toList());
        }).toList();
        var hints = new java.util.HashMap<Integer,String>();
        for (int old : order) {
            if (p.constructorHints.containsKey(old)) hints.put(ids[old], p.constructorHints.get(old));
        }
        return new Projection(nodes, java.util.Map.copyOf(hints));
    }

    private int add(Kind kind, Integer... targets) {
        if (reverse.size() >= 4096 || targets.length > 32768 - edges)
            throw new IllegalArgumentException("E_ERROR_PATH_BUDGET");
        var canonical = java.util.Arrays.stream(targets).distinct().sorted().toList();
        edges += canonical.size();
        reverse.add(new Node(kind, canonical));
        return reverse.size() - 1;
    }

    private int sequence(List<Ast.Stmt> body, int next, int throwTarget, int depth) {
        if (depth > 30 || body.size() > 4096)
            throw new IllegalArgumentException("E_ERROR_PATH_DEPTH_OR_BUDGET");
        for (int i = body.size() - 1; i >= 0; i--) {
            var statement = body.get(i);
            if (statement instanceof Ast.BlockStmt block) {
                next = sequence(block.body(), next, throwTarget, depth + 1);
            } else if (statement instanceof Ast.ReturnStmt ret) {
                // Literal or void returns only; arbitrary expression evaluation
                // can have an unmodeled effect. Never synthesize a return on it.
                next = ret.value() == null || ret.value() instanceof Ast.LiteralExpr
                        ? add(Kind.RETURN) : add(Kind.GAP);
            } else if (statement instanceof Ast.IfStmt iff) {
                int otherwise = sequence(iff.elseBody(), next, throwTarget, depth + 1);
                if (iff.branches().size() > 4096)
                    throw new IllegalArgumentException("E_ERROR_PATH_BUDGET");
                for (int j = iff.branches().size() - 1; j >= 0; j--) {
                    var arm = iff.branches().get(j);
                    int yes = sequence(arm.body(), next, throwTarget, depth + 1);
                    if (arm.condition() instanceof Ast.LiteralExpr lit && lit.value() instanceof Boolean b) {
                        otherwise = b ? yes : otherwise;
                    } else {
                        // Both branch candidates plus unknown condition effects.
                        otherwise = add(Kind.STEP, yes, otherwise, add(Kind.GAP));
                    }
                }
                next = otherwise;
            } else if (statement instanceof Ast.TryStmt attempt) {
                if (!attempt.hasCatch() || !attempt.finallyBody().isEmpty()) {
                    // Finally may change every exit, including panic and return.
                    next = add(Kind.GAP);
                } else {
                    // Compile the handler with the OUTER throw continuation:
                    // a new failure in a handler must not re-enter that handler.
                    int handler = sequence(attempt.catchBody(), next, throwTarget, depth + 1);
                    // Lexical eligibility is not verified dynamic matching.
                    // Retain the conditional catch, decline and gap alternatives.
                    int candidate = add(Kind.STEP, handler, throwTarget, add(Kind.GAP));
                    next = sequence(attempt.body(), next, candidate, depth + 1);
                }
            } else if (statement instanceof Ast.ExprStmt expr
                    && expr.expression() instanceof Ast.RuntimeCallExpr op
                    && op.arguments().size() == 1) {
                // Operand evaluation and dynamic recovery/caller routing remain
                // unknown. The explicit event is a structural candidate only.
                int gap = add(Kind.GAP);
                int event = switch (op.operation()) {
                    case "throw" -> add(Kind.THROW, throwTarget, gap);
                    case "raise" -> add(Kind.RAISE, add(Kind.PROPAGATE), gap);
                    case "panic" -> add(Kind.PANIC);
                    default -> gap;
                };
                // Only an explicit non-generic Error constructor is admitted as
                // a spelling hint. This is NOT resolved nominal identity.
                if ((op.operation().equals("throw") || op.operation().equals("raise"))
                        && op.arguments().getFirst() instanceof Ast.NewExpr n
                        && n.type().name().equals("Error") && n.type().arguments().isEmpty()
                        && !n.type().inferArguments()) {
                    constructorHints.put(event, "Error");
                }
                next = add(Kind.STEP, event, gap);
            } else {
                // Includes defers, calls, loops, tasks,
                // binding initialization and all unmodeled resource effects.
                next = add(Kind.GAP);
            }
        }
        return next;
    }
}

package dev.oreslang.types;

import dev.oreslang.ast.Ast;
import dev.oreslang.types.Types.AggregateKind;
import dev.oreslang.types.Types.Primitive;
import dev.oreslang.types.Types.Record;
import dev.oreslang.types.Types.Tuple;
import dev.oreslang.types.Types.TupleKind;
import dev.oreslang.types.Types.Type;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Writes out record spreads in a call: {@code f(...r)} becomes {@code f(a: r.a, b: r.b)}.
 *
 * <p>A closed record spreads by field name. A tuple or fixed array spreads by position,
 * and is written out here only when the call also has names; every other tuple spread
 * keeps its ordinary lowering. The names then follow the rules of named arguments.
 */
final class SpreadArgumentsV1 {
    private SpreadArgumentsV1() { }

    /**
     * The arguments without spreads, or null when this call needs no change.
     *
     * @param typeOf  the type of a spread value, without its borrow
     * @param isBound whether a name is a local value
     */
    static List<Ast.Expr> expand(List<Ast.Expr> arguments, Function<Ast.Expr, Type> typeOf, Predicate<String> isBound) {
        List<Type> types = new ArrayList<>(arguments.size());
        boolean names = false;
        boolean spreads = false;
        for (Ast.Expr argument : arguments) {
            Type type = argument instanceof Ast.SpreadExpr spread ? typeOf.apply(spread.expression()) : null;
            types.add(type);
            spreads |= type != null;
            names |= argument instanceof Ast.NamedArgExpr || isRecord(type);
        }
        if (!names || !spreads) return null;

        List<Ast.Expr> written = new ArrayList<>();
        Set<String> labels = new HashSet<>();
        boolean named = false;
        for (int i = 0; i < arguments.size(); i++) {
            Ast.Expr argument = arguments.get(i);
            List<Ast.Expr> values = argument instanceof Ast.SpreadExpr spread
                    ? values(spread.expression(), types.get(i), isBound) : List.of(argument);
            for (Ast.Expr value : values) {
                if (value instanceof Ast.NamedArgExpr label) {
                    named = true;
                    if (!labels.add(label.name())) {
                        throw new IllegalArgumentException("E_NAMED_DUPLICATE: duplicate named argument '" + label.name() + "'");
                    }
                } else if (named) {
                    throw new IllegalArgumentException("E_NAMED_ORDER: positional arguments cannot follow named arguments");
                }
                written.add(value);
            }
        }
        return written;
    }

    private static boolean isRecord(Type type) {
        return type instanceof Record record && record.kind() == AggregateKind.RECORD;
    }

    private static List<Ast.Expr> values(Ast.Expr value, Type type, Predicate<String> isBound) {
        List<Ast.Expr> values = new ArrayList<>();
        if (isRecord(type)) {
            if (value instanceof Ast.ObjectExpr literal && literal.fields().stream().noneMatch(Ast.ObjectField::spread)) {
                for (Ast.ObjectField field : literal.fields()) {
                    values.add(new Ast.NamedArgExpr(field.name(), field.value()));
                }
                return values;
            }
            requireRepeatable(value, isBound);
            Map<String, Type> members = ((Record) type).members();
            // Reading a field that owns something moves the whole record, so such a field is read last.
            List<String> fields = members.keySet().stream().sorted(Comparator
                    .comparing((String field) -> !(members.get(field) instanceof Primitive))
                    .thenComparing(Comparator.naturalOrder())).toList();
            for (String field : fields) {
                values.add(new Ast.NamedArgExpr(field, new Ast.MemberExpr(value, field)));
            }
            return values;
        }
        if (type instanceof Tuple tuple
                && (tuple.kind() == TupleKind.TUPLE || tuple.kind() == TupleKind.FIXED_ARRAY)) {
            if (value instanceof Ast.TupleExpr literal && literal.elements().size() == tuple.elements().size()) {
                return literal.elements();
            }
            requireRepeatable(value, isBound);
            for (long slot = 0; slot < tuple.elements().size(); slot++) {
                values.add(new Ast.IndexExpr(value, new Ast.LiteralExpr(slot)));
            }
            return values;
        }
        throw new IllegalArgumentException("a call spread needs a record with known fields, a tuple or a fixed array; got "
                + type);
    }

    /** Each field reads the value again, so it must be a local value or a field of one. */
    private static void requireRepeatable(Ast.Expr value, Predicate<String> isBound) {
        Ast.Expr root = value;
        while (root instanceof Ast.MemberExpr member) root = member.receiver();
        if (root instanceof Ast.NameExpr name && isBound.test(name.name())) return;
        throw new IllegalArgumentException("E_UNSUPPORTED: this compiler spreads a record only from a literal or a "
                + "local value; write 'const r = ...;' first, then '...r'");
    }
}

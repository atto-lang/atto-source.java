package dev.oreslang.ast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One {@code upgrade from (...)} or {@code downgrade to (...)} block of an actor
 * (atto-spec proposals/actor-upgrade-from-syntax-v1.md): how to build one
 * version's state from another's.
 *
 * <p>Each assignment is a hidden static function of the actor whose parameters
 * are the fields being read, so the ordinary type checker checks it. Its body is
 * restricted to constants, arithmetic and those fields, so it cannot have an
 * effect. The runtime calls it with the old values ({@link #function}).</p>
 *
 * @param header   the other version's fields, in source order
 * @param computed fields the block assigns, in source order
 * @param dropped  fields the block discards with {@code drop!}, or moves with {@code take!}
 * @param arrays   the assigned array fields: the old array that each one gets, or "" if it
 *                 starts without elements. An array is carried whole, so it has no function.
 */
public record ActorMigration(int index, boolean reverse, List<Field> header,
                             List<String> computed, List<String> dropped, Map<String, String> arrays) {
    private static final String FUNCTION = "$migration_";
    private static final Set<String> PURE_INTEGER =
            Set.of("div_trunc", "rem", "mod", "bit_xor", "bit_and", "bit_or");
    private static final Set<String> PURE_BINARY = Set.of("+", "-", "*", "/", "%", "&", "|", "^", "<<", ">>", ">>>",
            "eq", "neq", "==", "!=", "<", "<=", ">", ">=", "and", "or", "&&", "||", "xor");

    /**
     * A state field. {@code type} is {@code int}, {@code bool}, {@code double}, {@code String},
     * {@code ActorRef<Name>}, {@code Array<T>}, {@code InvertedArray<Name>} or the name of an enum.
     */
    public record Field(String name, String type) { }

    /** {@code target.field = value;} */
    public record Assignment(String field, Ast.Expr value) { }

    public ActorMigration {
        header = List.copyOf(header);
        computed = List.copyOf(computed);
        dropped = List.copyOf(dropped);
        arrays = Map.copyOf(arrays);
    }

    public String title() { return title(reverse); }

    public static String title(boolean reverse) { return reverse ? "downgrade to" : "upgrade from"; }

    /** Name of the hidden function that computes {@code field}. */
    public String function(String field) { return FUNCTION + index + "_" + field; }

    /** What a hidden function stands for in a diagnostic, or null for any other method. */
    public static String describe(String method) {
        return method.startsWith(FUNCTION)
                ? "migration of actor field '" + method.substring(method.indexOf('_', FUNCTION.length()) + 1) + "'" : null;
    }

    /** Whether the header names exactly these fields with these types. */
    public boolean names(Map<String, String> schema) { return schema(header).equals(schema); }

    public static Map<String, String> schema(List<Field> fields) {
        Map<String, String> schema = new LinkedHashMap<>();
        for (Field field : fields) schema.put(field.name(), field.type());
        return schema;
    }

    /**
     * The canonical name of a state field type, or null if state cannot be
     * migrated from or to it. Another name must be an enum, which only the type
     * checker knows ({@code TypeChecker.checkMigratedTypes}).
     */
    public static String fieldType(Ast.TypeRef type) {
        if (type == null || type.isBorrow() || type.isRecordType()) return null;
        if (type.name().equals("ActorRef") && type.arguments().size() == 1) {
            Ast.TypeRef actor = type.arguments().getFirst();
            return actor.arguments().isEmpty() && !actor.isBorrow() && !actor.isRecordType() && !actor.isUnion()
                    && Character.isUpperCase(actor.name().charAt(0)) ? "ActorRef<" + actor.name() + ">" : null;
        }
        if (Set.of("Array", "InvertedArray").contains(type.name()) && type.arguments().size() == 1) {
            String element = fieldType(type.arguments().getFirst());
            boolean nominal = element != null && !element.contains("<") && !Set.of("int", "bool", "double", "String").contains(element);
            return element != null && !element.contains("<") && (nominal || type.name().equals("Array"))
                    ? type.name() + "<" + element + ">" : null;
        }
        if (!type.arguments().isEmpty()) return null;
        return switch (type.name()) {
            case "int" -> "int";
            case "float" -> "double";
            case "bool", "boolean" -> "bool";
            case "String", "string" -> "String";
            default -> isCapitalized(type.name()) ? type.name() : null;
        };
    }

    /** {@code Color}, also as an enum of a module or another file: {@code paint.Color}. */
    private static boolean isCapitalized(String name) {
        return Character.isUpperCase(name.charAt(name.lastIndexOf('.') + 1));
    }

    /** The actor that an {@code ActorRef<Name>} field refers to, or null for another type. */
    public static String referenced(String fieldType) {
        return fieldType.startsWith("ActorRef<") ? fieldType.substring("ActorRef<".length(), fieldType.length() - 1) : null;
    }

    public static boolean isArray(String fieldType) {
        return fieldType.startsWith("Array<") || fieldType.startsWith("InvertedArray<");
    }

    /** The element type of an array field. */
    public static String element(String fieldType) {
        return fieldType.substring(fieldType.indexOf('<') + 1, fieldType.length() - 1);
    }

    /** The type that a canonical field type names. */
    public static Ast.TypeRef typeRef(String fieldType) {
        int open = fieldType.indexOf('<');
        if (open < 0) return new Ast.TypeRef(fieldType.equals("double") ? "float" : fieldType, List.of(), false);
        return new Ast.TypeRef(fieldType.substring(0, open), List.of(typeRef(element(fieldType))), false);
    }

    /**
     * The old array that an array field is given, or "" for a new one without elements.
     *
     * @param types   the types of the fields being read
     * @param dropped gets the array if it moves
     */
    public static String array(String title, String field, String type, Ast.Expr value, String from,
                               Map<String, String> types, List<String> dropped, Set<String> read) {
        if (noElements(value)) {
            if (value instanceof Ast.NewExpr made && !made.type().inferArguments() && !type.equals(fieldType(made.type()))) {
                throw new IllegalArgumentException("E_TYPE: " + title + ": field '" + field + "' has another type than its new array");
            }
            return "";
        }
        boolean moves = value instanceof Ast.RuntimeCallExpr call && call.operation().equals("take");
        boolean named = value instanceof Ast.RuntimeCallExpr call && (moves || call.operation().equals("copy"))
                && call.arguments().size() == 1;
        String old = oldField(named ? ((Ast.RuntimeCallExpr) value).arguments().getFirst() : value, from);
        if (old == null) throw impure();
        if (!named) {
            throw new IllegalArgumentException("E_UPGRADE_MIGRATE_IMPURE: " + title + ": field '" + old
                    + "' is an array: write take! " + from + "." + old + " to move it, or copy! " + from + "." + old);
        }
        if (!types.containsKey(old)) throw new IllegalArgumentException("unknown actor field '" + old + "'");
        if (!type.equals(types.get(old))) {
            throw new IllegalArgumentException("E_TYPE: " + title + ": field '" + old + "' has another type than '" + field + "'");
        }
        if (dropped.contains(old)) {
            throw new IllegalArgumentException("E_UPGRADE_STATE_DUPLICATED: " + title + ": field '" + old
                    + "' is read after drop! or take!");
        }
        read.add(old);
        if (moves) dropped.add(old);
        return old;
    }

    private static String oldField(Ast.Expr expr, String from) {
        return expr instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr owner
                && owner.name().equals(from) ? member.member() : null;
    }

    /** {@code new Array<T>()}, {@code new InvertedArray<T>()} or {@code []}. */
    private static boolean noElements(Ast.Expr value) {
        return value instanceof Ast.NewExpr made && made.arguments().isEmpty()
                && Set.of("Array", "InvertedArray").contains(made.type().name())
                || value instanceof Ast.ListExpr list && list.elements().isEmpty();
    }

    private static IllegalArgumentException impure() {
        return new IllegalArgumentException("E_UPGRADE_MIGRATE_IMPURE: a migration block may only use constants, "
                + "arithmetic and the fields it is given, not calls or the new state");
    }

    /**
     * Rewrites {@code from.field} to a parameter and refuses every form that is
     * not plain arithmetic: no call can be checked for effects here.
     */
    public static Ast.Expr pure(Ast.Expr expr, String from, Map<String, String> source,
                                List<String> dropped, Set<String> read) {
        return new Purifier(from, source, dropped, read).pure(expr, Set.of());
    }

    /** What the hidden functions of one block name with {@code Name.member}: enums, if the block is pure. */
    public static Set<String> enumNames(Ast.MethodDecl function) {
        Set<String> names = new LinkedHashSet<>();
        collectEnumNames(function.body(), names);
        return names;
    }

    private static void collectEnumNames(Object node, Set<String> names) {
        if (node instanceof Ast.MemberExpr member && member.receiver() instanceof Ast.NameExpr owner
                && !owner.name().equals("Integer")) names.add(owner.name());
        for (Object child : SealedActorState.children(node)) collectEnumNames(child, names);
    }

    private static final class Purifier {
        private final String from;
        private final Map<String, String> source;
        private final List<String> dropped;
        private final Set<String> read;

        Purifier(String from, Map<String, String> source, List<String> dropped, Set<String> read) {
            this.from = from;
            this.source = source;
            this.dropped = dropped;
            this.read = read;
        }

        /** @param bound names that an enclosing {@code match} arm binds */
        private Ast.Expr pure(Ast.Expr expr, Set<String> bound) {
            return switch (expr) {
                case Ast.LiteralExpr literal -> literal;
                case Ast.NameExpr name when bound.contains(name.name()) -> name;
                case Ast.MemberExpr member when member.receiver() instanceof Ast.NameExpr owner
                        && owner.name().equals(from) -> {
                    String field = member.member();
                    if (!source.containsKey(field)) throw new IllegalArgumentException("unknown actor field '" + field + "'");
                    if (isArray(source.get(field))) {
                        throw new IllegalArgumentException("E_UPGRADE_MIGRATE_IMPURE: field '" + field
                                + "' is an array, and a block can only carry it whole: s.field = take! " + from + "." + field + ";");
                    }
                    if (dropped.contains(field)) {
                        throw new IllegalArgumentException(
                                "E_UPGRADE_STATE_DUPLICATED: field '" + field + "' is read after drop!");
                    }
                    read.add(field);
                    yield new Ast.NameExpr(parameter(field));
                }
                case Ast.MemberExpr member when member.receiver() instanceof Ast.NameExpr owner
                        && owner.name().equals("self") ->
                        throw new IllegalArgumentException("actor state guard may not use self");
                // Mood.Calm. The type checker makes sure that it is an enum.
                case Ast.MemberExpr member when enumCase(member, bound) -> member;
                case Ast.CallExpr call when call.callee() instanceof Ast.MemberExpr member && enumCase(member, bound)
                        && !call.typeArgumentsPresent() && call.arguments().size() == 1 -> new Ast.CallExpr(
                        call.callee(), call.typeArguments(), false,
                        List.of(payload(call.arguments().getFirst(), bound)), call.origin());
                case Ast.MatchExpr match -> {
                    List<Ast.MatchValueArm> arms = new ArrayList<>();
                    for (Ast.MatchValueArm arm : match.arms()) {
                        if (!arm.prefixStatements().isEmpty()) throw impure();
                        Set<String> names = new HashSet<>(bound);
                        bind(arm.pattern(), names);
                        arms.add(new Ast.MatchValueArm(arm.pattern(), arm.guard() == null ? null : pure(arm.guard(), names),
                                List.of(), pure(arm.value(), names), arm.resultType()));
                    }
                    yield new Ast.MatchExpr(pure(match.subject(), bound), arms, match.resultType(), match.first());
                }
                case Ast.UnaryExpr unary when Set.of("-", "+", "!", "not", "~").contains(unary.operator()) ->
                        new Ast.UnaryExpr(unary.operator(), pure(unary.operand(), bound));
                case Ast.BinaryExpr binary when PURE_BINARY.contains(binary.operator()) ->
                        new Ast.BinaryExpr(binary.operator(), pure(binary.left(), bound),
                                pure(binary.right(), bound));
                case Ast.ConditionalExpr choice -> new Ast.ConditionalExpr(
                        pure(choice.condition(), bound),
                        pure(choice.whenTrue(), bound),
                        pure(choice.whenFalse(), bound));
                case Ast.CallExpr call when call.callee() instanceof Ast.MemberExpr member
                        && member.receiver() instanceof Ast.NameExpr owner && owner.name().equals("Integer")
                        && PURE_INTEGER.contains(member.member()) && !call.typeArgumentsPresent() -> {
                    List<Ast.Expr> arguments = new ArrayList<>();
                    for (Ast.Expr argument : call.arguments()) {
                        arguments.add(pure(argument, bound));
                    }
                    yield new Ast.CallExpr(call.callee(), call.typeArguments(), false, arguments, call.origin());
                }
                default -> throw impure();
            };
        }

        private boolean enumCase(Ast.MemberExpr member, Set<String> bound) {
            return member.receiver() instanceof Ast.NameExpr owner && !bound.contains(owner.name())
                    && !owner.name().equals("Integer") && isCapitalized(owner.name());
        }

        /** The one argument of an enum case: a value, or the fields of its record. */
        private Ast.Expr payload(Ast.Expr argument, Set<String> bound) {
            if (!(argument instanceof Ast.ObjectExpr record)) return pure(argument, bound);
            if (record.kind() == Ast.ObjectKind.EXPLICIT_STRUCT) throw impure();
            List<Ast.ObjectField> fields = new ArrayList<>();
            for (Ast.ObjectField field : record.fields()) {
                if (field.spread()) throw impure();
                fields.add(new Ast.ObjectField(field.name(), pure(field.value(), bound), false));
            }
            return new Ast.ObjectExpr(fields, record.kind(), record.declaredFields());
        }

        private void bind(Ast.Pattern pattern, Set<String> names) {
            switch (pattern) {
                case Ast.WildcardPattern any -> { }
                case Ast.LiteralPattern literal -> { }
                case Ast.BindingPattern binding -> {
                    if (binding.name().equals(from)) throw new IllegalArgumentException("a pattern cannot rename a migration binder");
                    names.add(binding.name());
                }
                case Ast.ConstructorPattern constructor -> constructor.arguments().forEach(part -> bind(part, names));
                case Ast.RecordPattern record -> record.fields().forEach(field -> bind(field.value(), names));
                default -> throw impure();
            }
        }
    }

    private static String parameter(String field) { return "$old_" + field; }

    /** The hidden function for one assignment. {@code type} is the type of the field it builds. */
    public static Ast.MethodDecl function(String name, List<Field> source, String type, Ast.Expr value) {
        List<Ast.Param> parameters = new ArrayList<>();
        for (Field field : source) {
            if (isArray(field.type())) continue;
            parameters.add(new Ast.Param(typeRef(field.type()), parameter(field.name())));
        }
        return new Ast.MethodDecl(name, Ast.Visibility.PRIVATE, true, false, false, false, null, List.of(),
                parameters, typeRef(type), List.of(), List.of(new Ast.ReturnStmt(value)));
    }

    /** Nothing disappears unless the source says so: every field read from is carried, used or dropped. */
    public void requireDisposed(List<Field> own, Set<String> read, String from) {
        List<Field> source = reverse ? own : header;
        List<Field> target = reverse ? header : own;
        for (Field field : source) {
            boolean carried = target.contains(field) && !computed.contains(field.name());
            if (!carried && !read.contains(field.name()) && !dropped.contains(field.name())) {
                throw new IllegalArgumentException("E_UPGRADE_FIELD_UNDISPOSED: " + title() + ": field '"
                        + field.name() + "' is neither read nor carried; use it or write 'drop! "
                        + from + "." + field.name() + ";'");
            }
        }
    }

    /**
     * Every field built is assigned, carried, or starts from its literal.
     * {@code literals} are the fields whose literal {@code on_start} keeps.
     */
    public void requireSourced(List<Field> own, Set<String> literals) {
        List<Field> source = reverse ? own : header;
        for (Field field : reverse ? header : own) {
            boolean carried = source.contains(field) && !dropped.contains(field.name());
            if (!carried && !computed.contains(field.name()) && (reverse || !literals.contains(field.name()))) {
                throw new IllegalArgumentException("E_UPGRADE_FIELD_UNSOURCED: " + title() + ": field '"
                        + field.name() + "' is neither assigned nor carried");
            }
        }
    }

    /** The state fields of an actor before or after its sealed state is lowered; null if one cannot migrate. */
    public static List<Field> fields(List<Ast.FieldDecl> plain, List<Ast.ProtectedStateField> sealed) {
        List<Field> fields = new ArrayList<>();
        for (Ast.FieldDecl field : plain) {
            fields.add(new Field(SealedActorState.sourceName(field.name()), fieldType(field.type())));
        }
        for (Ast.ProtectedStateField field : sealed) fields.add(new Field(field.name(), fieldType(field.type())));
        return fields.stream().anyMatch(field -> field.type() == null) ? null : fields;
    }

    /** Whether a live actor can start this new field from its declaration. */
    public static boolean isLiteral(Ast.Expr initializer, String type) {
        Ast.Expr literal = initializer instanceof Ast.UnaryExpr unary && "-".equals(unary.operator())
                && ("int".equals(type) || "double".equals(type)) ? unary.operand() : initializer;
        if (type != null && isArray(type)) return noElements(initializer);
        if (type == null || !(literal instanceof Ast.LiteralExpr value)) return false;
        return switch (type) {
            case "int" -> value.value() instanceof Long || value.value() instanceof Integer;
            case "bool" -> value.value() instanceof Boolean;
            case "double" -> value.value() instanceof Double;
            case "String" -> value.value() instanceof String;
            default -> false;
        };
    }

    /**
     * Fields with a literal that {@code on_start}, which an upgrade does not run, does not replace.
     * A new array counts unless {@code on_start} names it: it may add elements.
     */
    public static Set<String> literals(List<Ast.FieldDecl> plain, List<Ast.ProtectedStateField> sealed,
                                       List<Ast.MethodDecl> methods) {
        Set<String> literals = new LinkedHashSet<>();
        for (Ast.FieldDecl field : plain) {
            if (isLiteral(field.initializer(), fieldType(field.type()))) {
                literals.add(SealedActorState.sourceName(field.name()));
            }
        }
        for (Ast.ProtectedStateField field : sealed) {
            if (isLiteral(field.initializer(), fieldType(field.type()))) literals.add(field.name());
        }
        for (Ast.MethodDecl method : methods) {
            if (method.name().equals("on_start") && method.parameters().isEmpty()) {
                literals.removeAll(SealedActorState.assignedFields(method, methods));
                Set<String> named = SealedActorState.namedMembers(method, methods);
                for (Ast.FieldDecl field : plain) {
                    String type = fieldType(field.type());
                    if (type != null && isArray(type) && named.contains(SealedActorState.sourceName(field.name()))) {
                        literals.remove(SealedActorState.sourceName(field.name()));
                    }
                }
            }
        }
        return literals;
    }

    /** No two blocks of one direction may name the same fields. */
    public static void requireDistinct(List<ActorMigration> blocks) {
        Set<String> seen = new HashSet<>();
        for (ActorMigration block : blocks) {
            if (!seen.add(block.title() + new java.util.TreeMap<>(schema(block.header())))) {
                throw new IllegalArgumentException(block.title() + ": two blocks name the same fields");
            }
        }
    }
}

package dev.oreslang.compiler;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.UUID;
import static dev.oreslang.compiler.SourceIdentityV1.Domain.*;

/** Host-only adapter for already resolved, compiler-owned macro bindings.
 *  The resolver must authenticate the binding and supply checked constant arguments.
 */
final class SourceIdentityMacroValues {
    enum Binding {
        FILE_NAME, FILE_PATH, LINE, COLUMN, FILE_ID, ROUTINE_ID, TYPE_ID,
        NAMED_ID, NAMESPACED_ID, TRACE, TRACE_EXPLICIT, TRACE_LABEL,
        TRACE_LABEL_EXPLICIT, TRACE_LABEL_FILE
    }
    sealed interface Argument permits Text, Id, TypeKey {}
    record Text(String value) implements Argument {}
    record Id(UUID value) implements Argument {}
    record TypeKey(String value) implements Argument {}
    sealed interface Value permits TextValue, CoordinateValue, UuidValue {}
    record TextValue(String value) implements Value {}
    record CoordinateValue(long value) implements Value {}
    record UuidValue(long high, long low) implements Value {
        byte[] networkBytes() { return ByteBuffer.allocate(16).putLong(high).putLong(low).array(); }
        static UuidValue from(UUID id) { return new UuidValue(id.getMostSignificantBits(), id.getLeastSignificantBits()); }
    }
    private final SourceIdentityRegistry inventory;
    SourceIdentityMacroValues(SourceIdentityRegistry inventory) {
        if (inventory == null) throw invalid();
        this.inventory = inventory;
    }
    // Called only after the resolver has identified the compiler-owned trace macro family.
    static Binding traceBinding(List<Argument> args) {
        if (args == null) throw invalid();
        return switch (args.size()) {
            case 0 -> Binding.TRACE;
            case 1 -> { if (!(args.get(0) instanceof Text)) throw invalid(); yield Binding.TRACE_LABEL; }
            case 2 -> {
                if (!(args.get(0) instanceof Text)) throw invalid();
                if (args.get(1) instanceof Id) yield Binding.TRACE_EXPLICIT;
                if (args.get(1) instanceof Text) yield Binding.TRACE_LABEL_EXPLICIT;
                throw invalid();
            }
            case 3 -> {
                if (!(args.get(0) instanceof Text) || !(args.get(1) instanceof Id)
                        || !(args.get(2) instanceof Text)) throw invalid();
                yield Binding.TRACE_LABEL_FILE;
            }
            default -> throw invalid();
        };
    }
    Value evaluate(Binding binding, SourceIdentityContext context, String declaration, List<Argument> args) {
        if (binding == null || context == null || args == null) throw invalid();
        if (context.routineKey() == null && (binding == Binding.ROUTINE_ID
                || binding == Binding.TRACE || binding == Binding.TRACE_LABEL))
            throw new IllegalArgumentException("source identity macro requires an enclosing routine");
        int arity = switch (binding) {
            case FILE_NAME, FILE_PATH, LINE, COLUMN, FILE_ID, ROUTINE_ID, TRACE -> 0;
            case TYPE_ID, NAMED_ID, TRACE_LABEL -> 1;
            case NAMESPACED_ID, TRACE_EXPLICIT, TRACE_LABEL_EXPLICIT -> 2;
            case TRACE_LABEL_FILE -> 3;
        };
        boolean labeled = switch (binding) {
            case TRACE_LABEL, TRACE_LABEL_EXPLICIT, TRACE_LABEL_FILE -> true;
            default -> false;
        };
        if (args.size() != arity || (labeled ? declaration == null || declaration.isEmpty() : declaration != null)) throw invalid();
        if (args.stream().anyMatch(a -> a == null)) throw invalid();
        args = List.copyOf(args);
        String pkg = context.packageId();
        long[] children = context.expansionPath().stream().mapToLong(Long::longValue).toArray();
        return switch (binding) {
            case FILE_NAME -> new TextValue(context.fileName());
            case FILE_PATH -> new TextValue(context.path());
            case LINE -> new CoordinateValue(context.line());
            case COLUMN -> new CoordinateValue(context.column());
            case FILE_ID -> result(FILE, pkg, null, context.path());
            case ROUTINE_ID -> result(ROUTINE, pkg, null, context.routineKey());
            case TYPE_ID -> result(TYPE, pkg, null, type(args.get(0)));
            case NAMED_ID -> result(NAMED, pkg, null, text(args.get(0)));
            case NAMESPACED_ID -> result(NAMED_NS, pkg, null, text(args.get(0)), text(args.get(1)));
            case TRACE -> result(TRACE_SITE, pkg, null, context.path(), context.routineKey(), context.line(), context.column(), children);
            case TRACE_EXPLICIT -> result(TRACE_SITE_EXPLICIT, pkg, null, text(args.get(0)), id(args.get(1)), context.path(), context.line(), context.column(), children);
            case TRACE_LABEL -> result(SourceIdentityV1.Domain.TRACE_LABEL, pkg, declaration, context.routineKey(), text(args.get(0)));
            case TRACE_LABEL_EXPLICIT -> result(SourceIdentityV1.Domain.TRACE_LABEL_EXPLICIT, pkg, declaration, text(args.get(0)), text(args.get(1)));
            case TRACE_LABEL_FILE -> result(SourceIdentityV1.Domain.TRACE_LABEL_FILE, pkg, declaration, text(args.get(0)), id(args.get(1)), text(args.get(2)));
        };
    }
    private UuidValue result(SourceIdentityV1.Domain domain, String pkg, String declaration, Object... args) {
        return UuidValue.from(inventory.register(domain, pkg, declaration, args));
    }
    private static String text(Argument a) { if (a instanceof Text t) return t.value(); throw invalid(); }
    private static String type(Argument a) { if (a instanceof TypeKey t) return t.value(); throw invalid(); }
    private static UUID id(Argument a) { if (a instanceof Id i) return i.value(); throw invalid(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("invalid resolved source identity macro arguments"); }
}

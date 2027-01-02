package dev.oreslang.runtime;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** Trusted bridge for emitted critical scalar bodies; a view never leaves its physical loan. */
public final class CompiledScalarState implements AutoCloseable {
    private final SealedActorStateRegion region;

    private CompiledScalarState(SealedActorStateRegion region) { this.region = region; }

    public static CompiledScalarState allocate(SharedCodeImageStore.CodeImage image, String actorType,
                                              Map<String, ?> initial, Set<String> immutable, boolean serial) {
        return new CompiledScalarState(SealedActorStateRegion.allocateCompiled(image, actorType, initial, immutable, serial));
    }

    SealedActorStateRegion region() { return region; }

    /** One consistent copy of every field, in schema order. Used only by the drained upgrade turn. */
    Map<String, Object> snapshot(java.util.List<CompiledActorUpgradeV1.Field> fields) {
        return region.read(view -> {
            Map<String, Object> values = new LinkedHashMap<>();
            for (var field : fields) values.put(field.name(), switch (field.type()) {
                case "int" -> view.readInt(field.name());
                case "bool" -> view.readBool(field.name());
                default -> view.readString(field.name());
            });
            return values;
        });
    }
    /** See {@link AttoSealedStateCells#trackSteps}. */
    public void trackSteps() { region.trackSteps(); }
    public void commitStep() { region.commitStep(); }
    public void rollbackStep() { region.rollbackStep(); }
    @Override public void close() { region.close(); }

    public <T> T read(Function<Loan, T> block) { return region.read(view -> run(view, false, block)); }
    public <T> T write(Function<Loan, T> block) { return region.write(view -> run(view, true, block)); }

    /**
     * One field, for a guard that stands in place because it calls functions or has loops. Nothing else of the actor
     * runs before such a guard ends, and what it wrote before an error stays, as in a program that runs from source.
     */
    public long getInt(String field) { return region.read(view -> view.readInt(field)); }
    public boolean getBool(String field) { return region.read(view -> view.readBool(field)); }
    public String getString(String field) { return region.read(view -> view.readString(field)); }
    public void setInt(String field, long value) { region.write(view -> { view.writeInt(field, value); return null; }); }
    public void setBool(String field, boolean value) { region.write(view -> { view.writeBool(field, value); return null; }); }
    public void setString(String field, String value) { region.write(view -> { view.writeString(field, value); return null; }); }

    private static <T> T run(SealedActorStateRegion.LoanView view, boolean writable, Function<Loan, T> block) {
        Loan loan = new Loan(view, writable);
        try {
            T result = block.apply(loan);
            if (result != null && !(result instanceof Long || result instanceof Boolean || result instanceof String))
                throw new SecurityException("compiled state may only return a scalar value");
            if (writable) view.commitScalars(loan.staged);
            return result;
        } finally {
            loan.staged.clear();
        }
    }

    /** Compiler-only scoped accessor. Every access, including a staged hit, revalidates the receipt. */
    public static final class Loan {
        private final SealedActorStateRegion.LoanView view;
        private final boolean writable;
        private final Map<String, Object> staged = new LinkedHashMap<>();

        private Loan(SealedActorStateRegion.LoanView view, boolean writable) {
            this.view = view;
            this.writable = writable;
        }
        public long readInt(String field) { return (Long) staged.getOrDefault(field, view.readInt(field)); }
        public boolean readBool(String field) { return (Boolean) staged.getOrDefault(field, view.readBool(field)); }
        public String readString(String field) { return (String) staged.getOrDefault(field, view.readString(field)); }
        public void writeInt(String field, long value) { view.readInt(field); stage(field, value); }
        public void writeBool(String field, boolean value) { view.readBool(field); stage(field, value); }
        public void writeString(String field, String value) { view.readString(field); stage(field, Objects.requireNonNull(value)); }
        private void stage(String field, Object value) {
            if (!writable) throw new SecurityException("read-only compiled state loan");
            staged.put(field, value);
        }
    }
}

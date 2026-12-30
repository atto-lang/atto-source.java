package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Physical scalar storage substrate for compiler-sealed actor state.
 *
 * <p>Package-private by design: never a guest-callable allocator, handle,
 * reflection escape hatch or replacement for MIR lowering. The trusted source
 * actor executor may allocate it only while ActorRuntime has installed the
 * actual actor execution context. Future lowering must additionally prove
 * checked critical syntax, field identity and non-suspending effects.</p>
 *
 * <p>Every read/write revalidates the runtime-minted actor identity, execution
 * segment and the active {@link ActorReadWriteLoans} ticket. Retirement fences
 * access immediately and waits for the lexical finally release before
 * reclaiming scalar storage. No mutable state object/array escapes a view.</p>
 */
final class SealedActorStateRegion
        implements ActorRuntime.ActorOwnedGuestState, AutoCloseable {
    private final Object lock = new Object();
    private final ActorRuntime runtime;
    private final ActorRuntime.ActorId actorId;
    private final Object executionDomain;
    private final boolean serialReceive;
    private final LinkedHashMap<String, Slot> slots = new LinkedHashMap<>();
    private final ActorReadWriteLoans loans = new ActorReadWriteLoans();
    private long generation = 1;
    private boolean retired;
    private boolean physicalTasksQuiesced;
    private boolean reclaimed;

    private record Slot(Class<?> type, Object initial, boolean rebindable) {
        Slot {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(initial, "initial");
            if ((type != Long.class || !(initial instanceof Long))
                    && (type != Boolean.class || !(initial instanceof Boolean))
                    && (type != String.class || !(initial instanceof String s) || s.length() > 65536)) {
                throw new IllegalArgumentException("sealed slot must be typed int/bool");
            }
        }
    }

    // Values must remain region-owned; never expose this mutable array.
    private final Object[] values;

    /**
     * Translate only a compiler-owned actor declaration's distinct sealed
     * schema into runtime scalar slots. No ordinary ClassDecl.fields layout
     * is allowed. This does not turn off TypeChecker admission: the checked
     * critical HIR/MIR access path is still unimplemented.
     */
    static SealedActorStateRegion allocateFromSealedDeclaration(Ast.ClassDecl declaration) {
        requireAdmittedDeclaration(declaration);
        Map<String, Object> initialized = new LinkedHashMap<>();
        java.util.Set<String> immutableFields = new java.util.LinkedHashSet<>();
        for (Ast.ProtectedStateField field : declaration.sealedStateFields()) {
            if (!(field.initializer() instanceof Ast.LiteralExpr literal)) {
                throw new IllegalArgumentException("sealed initializer must be literal");
            }
            Object value = literal.value();
            boolean typed = (field.type().name().equals("int") && value instanceof Long)
                    || (field.type().name().equals("bool") && value instanceof Boolean)
                    || (java.util.Set.of("String", "string").contains(field.type().name()) && value instanceof String s && s.length() <= 65536);
            if (!typed || field.type().inferArguments() || !field.type().arguments().isEmpty()) {
                throw new IllegalArgumentException("sealed schema initializer type mismatch");
            }
            if (initialized.putIfAbsent(field.name(), value) != null) {
                throw new IllegalArgumentException("duplicate compiler-sealed state field");
            }
            if (!field.rebindable()) immutableFields.add(field.name());
        }
        return allocate(initialized, declaration.actorConcurrency().serialReceive(), immutableFields);
    }

    static void requireAdmittedDeclaration(Ast.ClassDecl declaration) {
        Objects.requireNonNull(declaration, "sealed actor declaration");
        SharedCodeImageStore.CodeImage admitted = ActorRuntime.currentActorCodeImage();
        String admittedType = ActorRuntime.currentSourceActorType();
        if (admitted == null || admittedType == null) {
            throw new SecurityException(
                    "sealed declaration requires an admitted source actor code image");
        }
        boolean exactDeclaration = false;
        int sameSimpleName = 0;
        for (Ast.ModuleDecl module : admitted.program().modules()) {
            for (Ast.Decl decl : module.declarations()) {
                if (!(decl instanceof Ast.ClassDecl actor)) continue;
                if (actor.name().equals(declaration.name())) sameSimpleName++;
                if (actor == declaration
                        && (admittedType.equals(actor.name())
                            || admittedType.equals(module.name() + "." + actor.name()))) {
                    exactDeclaration = true;
                }
            }
        }
        if (!exactDeclaration
                || (admittedType.equals(declaration.name()) && sameSimpleName != 1)) {
            throw new SecurityException(
                    "sealed actor declaration is not the admitted source actor type/image");
        }
        if (declaration.actorKind() == Ast.ActorKind.NONE
                || !declaration.fields().isEmpty()
                || declaration.sealedStateFields().isEmpty()
                || declaration.sealedStateFields().size() > 64) {
            throw new IllegalArgumentException("not a valid compiler-sealed actor schema");
        }
    }

    static SealedActorStateRegion allocate(Map<String, ?> literalInitializers) {
        return allocate(literalInitializers, false, java.util.Set.of());
    }

    private static SealedActorStateRegion allocate(
            Map<String, ?> literalInitializers, boolean serialReceive,
            java.util.Set<String> immutableFields) {
        ActorRuntime current = ActorRuntime.currentActorRuntime();
        ActorRuntime.ActorId id = ActorRuntime.currentActorId().orElseThrow(
                () -> new SecurityException("sealed region allocation requires an actor turn"));
        Object domain = ActorRuntime.currentActorExecutionDomain();
        if (current == null || domain == null) {
            throw new SecurityException("sealed region allocation requires runtime actor authority");
        }
        return new SealedActorStateRegion(current, id, domain, literalInitializers, serialReceive, immutableFields);
    }

    private SealedActorStateRegion(ActorRuntime runtime, ActorRuntime.ActorId actorId,
                                   Object executionDomain, Map<String, ?> initializers,
                                   boolean serialReceive, java.util.Set<String> immutableFields) {
        this.runtime = Objects.requireNonNull(runtime);
        this.actorId = Objects.requireNonNull(actorId);
        this.executionDomain = Objects.requireNonNull(executionDomain);
        this.serialReceive = serialReceive;
        Objects.requireNonNull(initializers, "sealed schema");
        if (initializers.isEmpty() || initializers.size() > 64) {
            throw new IllegalArgumentException("sealed state requires 1..64 fields");
        }
        if (!initializers.keySet().containsAll(immutableFields)) {
            throw new IllegalArgumentException("immutable field not in sealed schema");
        }
        for (Map.Entry<String, ?> field : initializers.entrySet()) {
            String name = field.getKey();
            Object initial = field.getValue();
            if (name == null || !name.matches("[A-Za-z_][A-Za-z_0-9]*")) {
                throw new IllegalArgumentException("invalid sealed field identifier");
            }
            boolean rebindable = !immutableFields.contains(name);
            if (initial instanceof Long) slots.put(name, new Slot(Long.class, initial, rebindable));
            else if (initial instanceof Boolean) slots.put(name, new Slot(Boolean.class, initial, rebindable));
            else if (initial instanceof String) slots.put(name, new Slot(String.class, initial, rebindable));
            else throw new IllegalArgumentException("sealed field must initialize int/bool only");
        }
        values = slots.values().stream().map(Slot::initial).toArray();
    }

    @Override
    public ActorRuntime.ActorId ownerActorId() {
        return actorId;
    }

    @Override public boolean serialReceive() {
        return serialReceive;
    }

    private Object requireActorTurn() {
        if (ActorRuntime.currentActorRuntime() != runtime
                || !ActorRuntime.currentActorId().filter(actorId::equals).isPresent()
                || ActorRuntime.currentActorExecutionDomain() != executionDomain) {
            throw new SecurityException("sealed actor state accessed outside owner execution");
        }
        return ActorRuntime.currentMutexExecutionSegment();
    }

    /**
     * A callback-scope, non-transferable witness. Even if host code stores
     * the view, its accessors fail after return, after retirement, from a
     * different actor, and after a carrier/turn change. A view is NOT a
     * user-visible state handle.
     */
    final class LoanView {
        private final ActorReadWriteLoans.Ticket ticket;
        private final Object executionSegment;
        private final long issuedGeneration;
        private final boolean writable;
        private boolean released;

        private LoanView(ActorReadWriteLoans.Ticket ticket, Object executionSegment,
                         long issuedGeneration, boolean writable) {
            this.ticket = ticket;
            this.executionSegment = executionSegment;
            this.issuedGeneration = issuedGeneration;
            this.writable = writable;
        }

        private int index(String field, Class<?> requiredType, boolean mutation) {
            Objects.requireNonNull(field, "sealed field");
            synchronized (lock) {
                if (released || retired || reclaimed || generation != issuedGeneration
                        || !ticket.heldBy(executionSegment)
                        || requireActorTurn() != executionSegment) {
                    throw new IllegalStateException("stale or unauthenticated sealed state loan");
                }
                if (mutation && !writable) {
                    throw new SecurityException("read-only actor state loan cannot mutate");
                }
                int i = 0;
                for (Map.Entry<String, Slot> entry : slots.entrySet()) {
                    if (entry.getKey().equals(field)) {
                        if (entry.getValue().type() != requiredType) {
                            throw new IllegalArgumentException("sealed field type mismatch");
                        }
                        if (mutation && !entry.getValue().rebindable()) {
                            throw new SecurityException("immutable sealed val field cannot be rebound");
                        }
                        return i;
                    }
                    i++;
                }
                throw new IllegalArgumentException("unknown sealed state field");
            }
        }

        long readInt(String field) {
            synchronized (lock) {
                return (Long) values[index(field, Long.class, false)];
            }
        }

        boolean readBool(String field) {
            synchronized (lock) {
                return (Boolean) values[index(field, Boolean.class, false)];
            }
        }

        String readString(String field) {
            synchronized (lock) { return (String) values[index(field, String.class, false)]; }
        }

        void writeString(String field, String value) {
            Objects.requireNonNull(value, "sealed string");
            if (value.length() > 65536) throw new IllegalArgumentException("sealed String exceeds scalar slot bound");
            synchronized (lock) { values[index(field, String.class, true)] = value; }
        }

        /** Validate every staged scalar write under one physical loan lock,
         * then publish all of them together. A racing STOP wins before any
         * mutation or after the complete commit. */
        void commitScalars(Map<String, Object> staged) {
            synchronized (lock) {
                int[] indices = new int[staged.size()];
                Object[] next = new Object[staged.size()];
                int cursor = 0;
                for (var entry : staged.entrySet()) {
                    Object value = Objects.requireNonNull(entry.getValue());
                    if (!(value instanceof Long || value instanceof Boolean || value instanceof String text && text.length() <= 65536))
                        throw new IllegalArgumentException("invalid staged sealed scalar");
                    indices[cursor] = index(entry.getKey(), value.getClass(), true);
                    next[cursor++] = value;
                }
                for (int i = 0; i < indices.length; i++) values[indices[i]] = next[i];
            }
        }

        void writeInt(String field, long value) {
            synchronized (lock) {
                values[index(field, Long.class, true)] = value;
            }
        }

        void writeBool(String field, boolean value) {
            synchronized (lock) {
                values[index(field, Boolean.class, true)] = value;
            }
        }
    }

    <T> T read(Function<LoanView, T> block) {
        return withLoan(false, block);
    }

    <T> T write(Function<LoanView, T> block) {
        return withLoan(true, block);
    }

    private <T> T withLoan(boolean mutable, Function<LoanView, T> block) {
        Objects.requireNonNull(block, "state loan callback");
        Object segment = requireActorTurn();
        ActorReadWriteLoans.Ticket ticket;
        long currentGeneration;
        synchronized (lock) {
            if (retired || reclaimed) {
                throw new IllegalStateException("sealed actor state retired");
            }
            currentGeneration = generation;
            // A critical block cannot queue or suspend a carrier. Multiple
            // distinct logical handlers can read, but writes are exclusive.
            ticket = mutable ? loans.tryWrite(segment) : loans.tryRead(segment);
            if (ticket == null) {
                throw new IllegalStateException("critical state loan unavailable");
            }
        }
        LoanView view = new LoanView(ticket, segment, currentGeneration, mutable);
        try {
            T result = block.apply(view);
            // A runtime Future is not the only way to smuggle a
            // completion continuation out of critical scope. Host adapters
            // may return java.util.concurrent Future/CompletionStage too.
            // Lowered Atto critical methods must reject all such effects at
            // compile time; this is the independent runtime fail-closed gate.
            if (result instanceof OresFuture<?>
                    || result instanceof java.util.concurrent.Future<?>
                    || result instanceof java.util.concurrent.CompletionStage<?>) {
                throw new IllegalStateException(
                        "critical state loan cannot return an async future");
            }
            return result;
        } finally {
            synchronized (lock) {
                view.released = true;
            }
            try {
                ticket.close();
            } finally {
                synchronized (lock) {
                    reclaimIfQuiescent();
                }
            }
        }
    }

    /**
     * First phase of STOP: revoke new admissions and all existing views, but
     * retain storage even when no loan is active. Source continuations, actor
     * children and cleanup Tasks may still be physically running.
     */
    void sealOnStop() {
        synchronized (lock) {
            if (retired) return;
            retired = true;
            if (generation != Long.MAX_VALUE) generation++;
            loans.close();
        }
    }

    /**
     * Called only after ActorRuntime has physically quiesced source work.
     * This second phase can release scalars once the last lexical loan exits.
     */
    @Override
    public void close() {
        synchronized (lock) {
            sealOnStop();
            physicalTasksQuiesced = true;
            reclaimIfQuiescent();
        }
    }

    private void reclaimIfQuiescent() {
        // STOP and zero live loans are NOT sufficient. Physical task cleanup
        // must also be complete before this storage is retired.
        if (retired && physicalTasksQuiesced && !reclaimed
                && loans.activeCount() == 0) {
            java.util.Arrays.fill(values, null);
            slots.clear();
            reclaimed = true;
        }
    }

    /** Host-only observation for deterministic STOP race tests, no grant. */
    boolean isSealed() {
        synchronized (lock) {
            return retired;
        }
    }

    boolean isReclaimed() {
        synchronized (lock) {
            return reclaimed;
        }
    }

    int activeLoanCount() {
        return loans.activeCount();
    }
}

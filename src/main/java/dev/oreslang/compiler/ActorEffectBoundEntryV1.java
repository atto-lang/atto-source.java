package dev.oreslang.compiler;

import java.util.Objects;
import static dev.oreslang.compiler.ActorExecutionEffectsMirV1.*;

/** Compiler-side verified entry binding; trusted scheduler adapter must own the context. */
public final class ActorEffectBoundEntryV1 {
    private ActorEffectBoundEntryV1() { }
    public enum Domain { SHARED, ISOLATED, UNTRUSTED }
    public enum Phase { RUNNING, FENCED, RETIRED }
    public static final class Entry {
        private final Program program;
        private final int routine;
        private final Lane lane;
        private Entry(Program program, int routine, Lane lane) {
            this.program = program; this.routine = routine; this.lane = lane;
        }
        public Program program() { return program; }
        public int routine() { return routine; }
        public Lane lane() { return lane; }
    }
    public static Entry certify(Program program, int routine, Lane lane) {
        if (!verify(program, routine, lane)) throw new IllegalArgumentException("unverified effect entry");
        return new Entry(program, routine, lane);
    }
    /** A host-owned identity object; equality is deliberately object identity. */
    public static final class Scope {
        private final Object runtime, actor;
        private final long generation;
        private final Domain domain;
        public Scope(Object runtime, Object actor, long generation, Domain domain) {
            this.runtime = Objects.requireNonNull(runtime);
            this.actor = Objects.requireNonNull(actor);
            if (generation <= 0) throw new IllegalArgumentException("generation");
            this.generation = generation;
            this.domain = Objects.requireNonNull(domain);
        }
        private boolean matches(Scope other) {
            return runtime == other.runtime && actor == other.actor &&
                generation == other.generation && domain == other.domain;
        }
    }
    public static final class Binding {
        private final Entry entry;
        private final Scope scope;
        private Binding(Entry entry, Scope scope) { this.entry = entry; this.scope = scope; }
        public Entry entry() { return entry; }
    }
    /** Only a trusted host may bind an entry to an actor incarnation. */
    public static Binding bind(Entry entry, Scope scope) {
        return new Binding(Objects.requireNonNull(entry), Objects.requireNonNull(scope));
    }
    /** Pure predicate, not a dispatch or an authority mint. Caller must linearize with fencing. */
    public static boolean admits(Binding binding, Scope actual, Domain carrier,
                                 Lane granted, Phase phase, boolean outstandingCleanup) {
        Objects.requireNonNull(binding); Objects.requireNonNull(actual);
        Objects.requireNonNull(carrier); Objects.requireNonNull(granted); Objects.requireNonNull(phase);
        if (!binding.scope.matches(actual) || actual.domain != carrier ||
            binding.entry.lane != granted || phase == Phase.RETIRED) return false;
        return switch (granted) {
            case DATA, CONTROL -> phase == Phase.RUNNING;
            case CLEANUP -> outstandingCleanup;
        };
    }
}

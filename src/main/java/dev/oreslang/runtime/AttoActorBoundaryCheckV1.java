package dev.oreslang.runtime;

import static dev.oreslang.runtime.AttoSupervisorBoundaryV1.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Checks the life of one actor against the shared state machines of a supervisor and its
 * child (docs/ACTOR_BOUNDARY_CHECK_V1.md). Only for tests: the system property
 * {@code atto.actor.boundary} turns it on.
 *
 * <p>The runtime says what happens to an actor, and this steps both machines. It decides
 * nothing. The process stops when something happens that the table does not allow in that
 * state. Same rules as {@code MailBoundary} in atto-source.llvm.
 */
final class AttoActorBoundaryCheckV1 {
    static final boolean ON = Boolean.getBoolean("atto.actor.boundary");
    private static final int TRAIL = 24;
    private static final Set<ChildState> STARTS = EnumSet.of(ChildState.STARTING, ChildState.STOPPING_STARTING);
    private static final Set<ChildState> TURNS =
            EnumSet.of(ChildState.LIVE_SERVING_TURN, ChildState.LIVE_UPGRADING_DRAINING_TURN);
    private static final Set<ChildState> WAITS =
            EnumSet.of(ChildState.LIVE_SERVING_SUSPENDED, ChildState.LIVE_UPGRADING_DRAINING_SUSPENDED);
    private static final Set<ChildState> UPGRADES = EnumSet.of(ChildState.LIVE_UPGRADING_DRAINING_TURN,
            ChildState.LIVE_UPGRADING_DRAINING_SUSPENDED, ChildState.LIVE_UPGRADING_SWITCHING);
    /** The rules that were used, for a test to tell which ones it covers. */
    private static final Set<String> RULES = ConcurrentHashMap.newKeySet();

    static {
        String file = System.getProperty("atto.actor.boundary.rules");
        if (ON && file != null) Runtime.getRuntime().addShutdownHook(new Thread(() -> writeRules(Path.of(file))));
    }

    private final String name;
    private final Runnable onViolation;
    private final ArrayDeque<String> trail = new ArrayDeque<>();
    private ChildState child; // null: there has been none
    private SlotState slot = SLOT_INITIAL;
    private int open;
    private int limit = 1;

    AttoActorBoundaryCheckV1(String name) {
        // Not exit: that waits for actors, and this may hold their locks.
        this(name, () -> Runtime.getRuntime().halt(134));
    }

    AttoActorBoundaryCheckV1(String name, Runnable onViolation) {
        this.name = name;
        this.onViolation = onViolation;
    }

    static Set<String> rules() { return Set.copyOf(RULES); }

    synchronized void spawn(boolean stopping) {
        slot(SlotEvent.SPAWN, false);
        if (stopping) child(ChildEvent.STOP, false);
    }

    /** From above: the program ends, or the slot is given up. It does not start again. */
    synchronized void shut() { slot(SlotEvent.STOP, false); }

    /** {@code stop!}: it finishes the mail it has. */
    synchronized void stop() { if (child != null) child(ChildEvent.STOP, false); }

    synchronized void started() { child(ChildEvent.INIT_OK, false); }

    /** Turns while it stops, or after a failure, settle what it owns. The table has no events for them. */
    synchronized void mail(int most) {
        limit = most;
        if (child != ChildState.STOPPING_SETTLING) child(ChildEvent.MAIL, false);
    }

    synchronized void suspend() { if (serves()) child(ChildEvent.SUSPEND, false); }

    synchronized void resume() { if (serves()) child(ChildEvent.RESUME, false); }

    /** A receive is over. One that only waited for its tasks, or was cancelled, had no turn. */
    synchronized void ended() {
        if (WAITS.contains(child)) child(ChildEvent.RESUME, false);
        if (serves()) child(ChildEvent.TURN_END, false);
    }

    synchronized void failed() { child(STARTS.contains(child) ? ChildEvent.INIT_FAIL : ChildEvent.PANIC, false); }

    /** Everything of the incarnation is gone and the next one starts. */
    synchronized void restarted(boolean stopping) {
        child(ChildEvent.OWNED_SETTLED, true);
        slot(SlotEvent.BACKOFF_ELAPSED, false);
        if (stopping) child(ChildEvent.STOP, false);
    }

    synchronized void over(boolean failed) {
        if (child == null) { // it never ran
            child = ChildState.DONE;
            return;
        }
        if (failed && child != ChildState.FAILING) failed();
        child(ChildEvent.OWNED_SETTLED, false);
    }

    /** {@code due}: it is to run other code, and has handled the mail that only its present code can read. */
    synchronized void route(boolean due) {
        if (due && serves() && !UPGRADES.contains(child)) slot(SlotEvent.PROMOTE, false);
        else if (!due && UPGRADES.contains(child)) child(ChildEvent.UPGRADE_WITHDRAWN, false);
    }

    synchronized void late(boolean cancel) {
        if (UPGRADES.contains(child) && child != ChildState.LIVE_UPGRADING_SWITCHING)
            child(cancel ? ChildEvent.DRAIN_CANCEL : ChildEvent.DRAIN_TIMEOUT, false);
    }

    /** An actor takes up other code before its start hook without a word to anyone. */
    synchronized void switched(boolean done) {
        if (!STARTS.contains(child)) child(done ? ChildEvent.SWITCH_OK : ChildEvent.SWITCH_FAIL, false);
    }

    private boolean serves() {
        return TURNS.contains(child) || WAITS.contains(child) || child == ChildState.LIVE_SERVING_IDLE
                || child == ChildState.LIVE_UPGRADING_SWITCHING;
    }

    private void slot(SlotEvent event, boolean again) {
        var row = step("slot", SLOT, slot, event, guard -> switch (guard) {
            case NONE -> true;
            case BUDGET -> again;
            case EXHAUSTED -> !again;
            // An actor is sent to other code by route(), so at any other moment nothing is due.
            case ROUTE_STALE -> event == SlotEvent.PROMOTE;
            case ROUTE_OK -> event != SlotEvent.PROMOTE;
        });
        slot = row.target();
        switch (row.emit()) {
            case START_CHILD -> {
                if (child != null && child != ChildState.DONE) violation("start_child");
                child = CHILD_INITIAL;
                open = 0;
            }
            case SEND_STOP -> child(ChildEvent.STOP, false);
            case SEND_UPGRADE -> child(ChildEvent.UPGRADE, false);
            case NONE, CHARGE, ESCALATE -> { }
        }
    }

    private void child(ChildEvent event, boolean again) {
        ChildState before = child;
        var row = step("child", CHILD, child, event, guard -> switch (guard) {
            case NONE -> true;
            case ADMIT -> open < limit;
            case FULL -> open >= limit;
            case LAST -> open == 1;
            case MORE -> open > 1;
        });
        child = row.target();
        // The runtime only says `mail` when it has taken the message.
        if (event == ChildEvent.MAIL && (child == before || ++open > limit)) violation("a message was taken");
        if (event == ChildEvent.TURN_END) open--;
        if (child == ChildState.LIVE_UPGRADING_SWITCHING && open != 0)
            violation("the code changes while a receive is open");
        switch (row.emit()) {
            case READY -> slot(SlotEvent.READY, false);
            case STOPPED -> slot(SlotEvent.STOPPED, false);
            case FAILED -> slot(SlotEvent.FAILED, again);
            case UPGRADE_OK -> slot(SlotEvent.UPGRADE_OK, false);
            case UPGRADE_REFUSED -> slot(SlotEvent.UPGRADE_REFUSED, false);
            case NONE, CANCEL_OWNED, DEFER, REFUSE -> { }
        }
    }

    private <S, E, G, M> Row<S, E, G, M> step(String machine, List<Row<S, E, G, M>> rows, S state, E event,
            Predicate<G> holds) {
        for (Row<S, E, G, M> row : rows) {
            if (row.state() != state || row.event() != event || !holds.test(row.guard())) continue;
            if (row.target() == null) break;
            RULES.add(machine + " " + state + " " + event + " " + row.guard());
            if (trail.size() == TRAIL) trail.removeFirst();
            trail.addLast(machine + "." + event);
            return row;
        }
        throw violation(machine + "." + event);
    }

    private IllegalStateException violation(String event) {
        String text = "atto: actor " + name + ": `" + event + "` cannot happen here: child="
                + (child == null ? "-" : child) + " slot=" + slot + " open=" + open
                + "\natto: before that: " + String.join(" ", trail);
        IllegalStateException failure = new IllegalStateException(text);
        System.err.println(text);
        failure.printStackTrace();
        System.err.flush();
        onViolation.run();
        throw failure;
    }

    private static void writeRules(Path file) {
        try {
            Files.write(file, (String.join("\n", RULES.stream().sorted().toList()) + "\n").getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failure) {
            System.err.println("atto: the boundary rules were not written: " + failure);
        }
    }
}

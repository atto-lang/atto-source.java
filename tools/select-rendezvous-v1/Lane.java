import java.util.*;
import java.util.function.ToLongFunction;

// ENTRY_POINT
// Experimental single-owner execution. Only await can observe completion.
// There are no external producers or positive-duration timers in this profile.
class Lane {
    static class GuestError extends RuntimeException {
        GuestError(String code) { super(code); }
    }

    static class Channel {
        final int capacity;
        final ArrayDeque<Long> queue = new ArrayDeque<>();
        Channel(int capacity) { this.capacity = capacity; }
    }

    record Part(int ordinal, long value) {}
    record Hit(long version, int index, long key, List<Part> parts) {
        long value() {
            if (parts.size() != 1 || parts.getFirst().ordinal != -1)
                throw new GuestError("E_SELECTION_NO_VALUE");
            return parts.getFirst().value;
        }
        Part part(int i) {
            if (i >= parts.size() || parts.getFirst().ordinal < 0)
                throw new GuestError("E_SELECTION_MISSING_PART");
            return parts.get(i);
        }
        long boolMember(int index) {
            long n = member(index);
            if (n != 0 && n != 1) throw new GuestError("E_SELECT_BOOL_ENCODING");
            return n;
        }
        long member(int index) {
            return parts.stream().filter(p -> p.ordinal == index).findFirst().orElseThrow().value;
        }
    }

    // Handles retain only an installation token, never a channel or projection.
    // Identity comparison is intentional even for an identical replacement.
    static final class ArmHandle {
        final long key;
        ArmHandle(long key) { this.key = key; }
    }

    record Arm(long key, ArmHandle handle, Channel send, long payload, int take,
               List<Channel> inputs, ToLongFunction<Hit> project) {}
    static Arm send(long key, Channel ch, long payload) {
        return new Arm(key, new ArmHandle(key), ch, payload, 0, List.of(), null);
    }
    static Arm read(long key, int take, ToLongFunction<Hit> project, Channel... inputs) {
        return new Arm(key, new ArmHandle(key), null, 0, take, List.of(inputs), project);
    }
    static class Plan extends LinkedHashMap<Long, Arm> {
        // Snapshots of one generation share its turn. Publishing a new
        // generation inherits the turn but isolates subsequent commits.
        private static final class Turn { int next; }
        private Turn turn = new Turn();
        long version;
        ArmHandle handle(long key) {
            return Objects.requireNonNull(get(key), "missing arm").handle;
        }
        void dropHandle(ArmHandle token) {
            Arm arm = get(token.key);
            if (arm != null && arm.handle == token) drop(token.key);
        }
        List<Arm> pollOrder() {
            var order = new ArrayList<>(values());
            Collections.rotate(order, -turn.next);
            return order;
        }
        int commitTurn(Arm arm) {
            int index = 0;
            for (Arm current : values()) {
                if (current == arm) {
                    turn.next = (index + 1) % size();
                    return index;
                }
                index++;
            }
            throw new IllegalStateException("stale winner");
        }
        final Set<Long> disabled = new HashSet<>();
        boolean changed;
        void drop(long key) { changed |= remove(key) != null; disabled.remove(key); }
        void reset() { changed |= !isEmpty(); clear(); disabled.clear(); }
        void pause(long key, boolean paused) {
            if (containsKey(key)) changed |= paused ? disabled.add(key) : disabled.remove(key);
        }
        void add(Arm arm) {
            disabled.remove(arm.key);
            put(arm.key, arm);
            changed = true;
        }
        Plan copy() {
            Plan draft = new Plan();
            draft.putAll(this);
            draft.disabled.addAll(disabled);
            draft.version = version;
            draft.turn = turn;
            return draft;
        }
        void publish(Plan draft) {
            if (!draft.changed) return;
            long next = Math.incrementExact(version);
            clear();
            putAll(draft);
            disabled.clear();
            disabled.addAll(draft.disabled);
            Turn previous = turn;
            turn = new Turn();
            turn.next = previous.next;
            version = next;
        }
    }

    static class Ticket {
        final Plan plan;
        Hit result;
        RuntimeException failure;
        void finish(Arm arm, List<Part> parts) {
            int index = plan.commitTurn(arm);
            result = new Hit(plan.version, index, arm.key, List.copyOf(parts));
        }
        void project() {
            var fn = plan.get(result.key).project;
            if (fn == null) return;
            try {
                long value = fn.applyAsLong(result);
                result = new Hit(result.version, result.index, result.key, List.of(new Part(-1, value)));
            } catch (RuntimeException error) {
                failure = error;
            }
        }
        boolean cancelled;
        Ticket(Plan plan) { this.plan = plan; }
        Hit join() {
            if (failure != null) throw failure;
            if (cancelled) throw new GuestError("E_SELECT_CANCELLED");
            if (result == null) throw new GuestError("E_LIVE_SELECT_NO_PRODUCER");
            return result;
        }
    }

    final List<Ticket> pending = new ArrayList<>();

    Ticket start(Plan plan, boolean live) {
        Ticket ticket = new Ticket(live ? plan : plan.copy());
        pending.add(ticket);
        pump();
        return ticket;
    }

    void cancel(Ticket ticket) {
        if (pending.remove(ticket)) ticket.cancelled = true;
    }

    void write(Channel ch, long value) {
        if (ch.capacity > 0) {
            if (ch.queue.size() >= ch.capacity) throw new GuestError("E_LIVE_WRITE_WOULD_BLOCK");
            ch.queue.add(value);
            pump();
            return;
        }
        Plan plan = new Plan();
        plan.add(send(0, ch, value));
        Ticket writer = start(plan, false);
        if (pending.remove(writer)) throw new GuestError("E_LIVE_WRITE_WOULD_BLOCK");
    }

    record Edge(Ticket owner, Arm arm) {}

    // Find an augmenting path without consuming a message. A ticket offering
    // several sends may occupy at most one position in the final assignment.
    boolean assign(Ticket reader, Arm group, int index, Map<Ticket,Integer> used,
                   Edge[] edges, Set<Ticket> visited) {
        Channel input = group.inputs.get(index);
        for (Ticket writer : pending) {
            if (writer == reader || visited.contains(writer)) continue;
            for (Arm offer : writer.plan.pollOrder()) {
                if (offer.send != input || writer.plan.disabled.contains(offer.key)) continue;
                visited.add(writer);
                Integer old = used.get(writer);
                if (old == null || assign(reader, group, old, used, edges, visited)) {
                    used.put(writer, index);
                    edges[index] = new Edge(writer, offer);
                    return true;
                }
                break;
            }
        }
        return false;
    }

    boolean commit(Ticket reader, Arm group) {
        if (group.send != null) {
            if (group.send.queue.size() >= group.send.capacity) return false;
            group.send.queue.add(group.payload);
            reader.finish(group, List.of());
            return true;
        }
        var used = new HashMap<Ticket,Integer>();
        var edges = new Edge[group.inputs.size()];
        var chosen = new ArrayList<Integer>();
        for (int i = 0; i < edges.length && chosen.size() < group.take; i++) {
            Channel ch = group.inputs.get(i);
            if (ch.capacity == 0 ? assign(reader, group, i, used, edges, new HashSet<>())
                                 : !ch.queue.isEmpty()) chosen.add(i);
        }
        if (chosen.size() != group.take) return false;

        var parts = new ArrayList<Part>();
        for (int i : chosen) {
            Edge edge = edges[i];
            if (edge == null) {
                parts.add(new Part(i, group.inputs.get(i).queue.remove()));
            } else {
                parts.add(new Part(i, edge.arm.payload));
                edge.owner.finish(edge.arm, List.of());
            }
        }
        if (group.inputs.size() == 1 && group.project == null)
            parts.set(0, new Part(-1, parts.getFirst().value));
        reader.finish(group, parts);
        return true;
    }

    void pump() {
        // A successful turn retires at least one ticket. Restart in registration
        // order so newly freed buffer capacity can wake an earlier sender.
        while (true) {
            boolean progressed = false;
            outer: for (Ticket t : pending) {
                for (Arm arm : t.plan.pollOrder()) {
                    if (!t.plan.disabled.contains(arm.key) && commit(t, arm)) {
                        progressed = true;
                        break outer;
                    }
                }
            }
            if (!progressed) return;
            // Retire all participants before running the winning projection.
            var completed = pending.stream().filter(t -> t.result != null).toList();
            pending.removeAll(completed);
            completed.forEach(Ticket::project);
        }
    }
}

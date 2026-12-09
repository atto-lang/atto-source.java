package dev.oreslang.runtime;

import java.util.*;

/** Bounded abstract model, not a proof of Java runtime correspondence. */
final class CheckSupervisorLifecycle {
    enum Effect { NONE, STOP, ESCALATE, RESTART, DEFERRED, ADMITTED, RECORDED }
    enum Life { NONE, STARTING, READY, FAILED, RETIRED_FAILED }
    enum Action { POLL, RETRY, ACK, STOP, ESCALATE, RESTART, QUALIFY_OLD,
        GENERIC_APPLIED, GENERIC_FENCED, STOP_PROOF, START, DEFER, ABANDON,
        RESERVE_REPLACEMENT, RECORD, READY, FAIL, QUALIFY_FAILED, CONFIRM_READY,
        CONFIRM_FAILED, RELEASE_BLOCKER, STALE_DELIVERY, STALE_ATTEMPT }
    record State(int reserved, List<Integer> queue, int active, Effect effect,
                 boolean oldQualified, Life life, int starts, int allocations) {
        State { queue = List.copyOf(queue); }
    }
    record Edge(Action action, State next) { }
    record Prev(State state, Action action) { }
    static final int OLD = 1, NEW = 2, BLOCKER = 4;
    static long checks;
    static void require(boolean b, String message) {
        checks++;
        if (!b) throw new AssertionError(message);
    }
    static boolean has(State s, int id) { return (s.reserved & id) != 0; }
    static boolean unmanaged(Effect e) {
        return e == Effect.STOP || e == Effect.ESCALATE || e == Effect.RESTART;
    }
    static List<Integer> append(List<Integer> q, int id) {
        var result = new ArrayList<>(q); result.add(id); return result;
    }
    static State change(State s, int reserved, List<Integer> q, int active, Effect e, Life life) {
        return new State(reserved, q, active, e, s.oldQualified, life, s.starts, s.allocations);
    }
    static State settle(State s) {
        return change(s, s.reserved & ~s.active, s.queue, 0,
                s.active == OLD ? Effect.NONE : s.effect, s.life);
    }
    static State requeue(State s, Effect effect) {
        return change(s, s.reserved, append(s.queue, s.active), 0, effect, s.life);
    }
    static List<Edge> edges(State s, int capacity, boolean mutant, boolean pin) {
        var out = new ArrayList<Edge>();
        if (s.active == 0 && !s.queue.isEmpty()) {
            var eligible = new ArrayList<>(s.queue);
            int index = 0;
            // Candidate policy: preserve successor evidence until predecessor settles.
            if (pin && has(s, OLD) && s.effect == Effect.RECORDED && eligible.getFirst() == NEW)
                index = 1;
            if (index < eligible.size()) {
                int next = eligible.remove(index);
                out.add(new Edge(Action.POLL, change(s,s.reserved,eligible,next,s.effect,s.life)));
            }
        }
        if (s.active != 0) out.add(new Edge(Action.RETRY, requeue(s, s.effect)));
        if (s.active == NEW || (s.active == OLD && s.effect == Effect.NONE))
            out.add(new Edge(Action.ACK, settle(s)));
        if (s.active == OLD) {
            if (s.effect == Effect.NONE) {
                out.add(new Edge(Action.STOP, change(s,s.reserved,s.queue,OLD,Effect.STOP,s.life)));
                out.add(new Edge(Action.ESCALATE, change(s,s.reserved,s.queue,OLD,Effect.ESCALATE,s.life)));
                out.add(new Edge(Action.RESTART, change(s,s.reserved,s.queue,OLD,Effect.RESTART,s.life)));
            }
            if (unmanaged(s.effect) || (mutant && s.effect == Effect.ADMITTED)) {
                out.add(new Edge(Action.GENERIC_APPLIED, settle(s)));
                out.add(new Edge(Action.GENERIC_FENCED, requeue(s, Effect.NONE)));
            }
            if (s.effect == Effect.STOP && s.oldQualified)
                out.add(new Edge(Action.STOP_PROOF, settle(s)));
            if ((s.effect == Effect.RESTART || s.effect == Effect.DEFERRED) && s.oldQualified) {
                if (Integer.bitCount(s.reserved) == capacity)
                    out.add(new Edge(Action.DEFER, change(s,s.reserved,s.queue,OLD,Effect.DEFERRED,s.life)));
                else out.add(new Edge(Action.START, new State(s.reserved,s.queue,OLD,Effect.ADMITTED,
                        true,s.life,s.starts+1,s.allocations)));
            }
            if (s.effect == Effect.DEFERRED)
                out.add(new Edge(Action.ABANDON, requeue(s,Effect.NONE)));
            if (s.effect == Effect.RECORDED && s.life == Life.READY)
                out.add(new Edge(Action.CONFIRM_READY, settle(s)));
            if (s.effect == Effect.RECORDED && s.life == Life.RETIRED_FAILED && s.queue.contains(NEW))
                out.add(new Edge(Action.CONFIRM_FAILED, settle(s)));
        }
        if (has(s, OLD) && !s.oldQualified)
            out.add(new Edge(Action.QUALIFY_OLD,new State(s.reserved,s.queue,s.active,s.effect,
                    true,s.life,s.starts,s.allocations)));
        // Executor is independent of observation retry after the one-shot claim.
        if (s.effect == Effect.ADMITTED && s.life == Life.NONE && Integer.bitCount(s.reserved) < capacity)
            out.add(new Edge(Action.RESERVE_REPLACEMENT,new State(s.reserved|NEW,s.queue,s.active,s.effect,
                    s.oldQualified,Life.STARTING,s.starts,s.allocations+1)));
        if (s.effect == Effect.ADMITTED && s.life == Life.STARTING)
            out.add(new Edge(Action.RECORD,change(s,s.reserved,s.queue,s.active,Effect.RECORDED,s.life)));
        if (s.effect == Effect.RECORDED && s.life == Life.STARTING) {
            out.add(new Edge(Action.READY,change(s,s.reserved,s.queue,s.active,s.effect,Life.READY)));
            out.add(new Edge(Action.FAIL,change(s,s.reserved,append(s.queue,NEW),s.active,s.effect,Life.FAILED)));
        }
        if (s.life == Life.FAILED)
            out.add(new Edge(Action.QUALIFY_FAILED,change(s,s.reserved,s.queue,s.active,s.effect,Life.RETIRED_FAILED)));
        if (has(s,BLOCKER))
            out.add(new Edge(Action.RELEASE_BLOCKER,change(s,s.reserved&~BLOCKER,s.queue,s.active,s.effect,s.life)));
        // Abstract stale authority actions are explicit rejected/no-op edges.
        out.add(new Edge(Action.STALE_DELIVERY,s));
        out.add(new Edge(Action.STALE_ATTEMPT,s));
        return out;
    }
    static void invariant(State s, int capacity) {
        require(Integer.bitCount(s.reserved) <= capacity,"capacity exceeded");
        require(new HashSet<>(s.queue).size() == s.queue.size(),"duplicate queue entry");
        require(s.active == 0 || !s.queue.contains(s.active),"active also queued");
        for (int id : s.queue) require(has(s,id),"queue without reservation");
        require(s.active == 0 || has(s,s.active),"lease without reservation");
        require(has(s,OLD) == (s.active == OLD || s.queue.contains(OLD)),"old notice lost");
        require(has(s,OLD) || s.effect == Effect.NONE,"orphan old authority");
        require(s.starts <= 1 && s.allocations <= s.starts,"duplicate managed execution");
        require(s.starts == 0 || s.oldQualified,"execution before retirement");
        require(s.life == Life.NONE || s.allocations == 1,"replacement without allocation");
        require(!has(s,NEW) || s.life != Life.NONE,"replacement slot without actor");
        if (has(s,NEW) && (s.life == Life.FAILED || s.life == Life.RETIRED_FAILED))
            require(s.queue.contains(NEW) || s.active == NEW,"replacement notice lost");
        if (s.effect == Effect.DEFERRED) require(s.starts == 0,"deferred after admission");
    }
    static void transition(State s, Edge e) {
        State n=e.next;
        int delta=Integer.bitCount(n.reserved)-Integer.bitCount(s.reserved);
        int expected=switch(e.action) {
            case RESERVE_REPLACEMENT -> 1;
            case ACK, GENERIC_APPLIED, STOP_PROOF, CONFIRM_READY, CONFIRM_FAILED, RELEASE_BLOCKER -> -1;
            default -> 0;
        };
        require(delta == expected,"reservation delta " + e.action);
        if (e.action == Action.GENERIC_APPLIED || e.action == Action.GENERIC_FENCED)
            require(unmanaged(s.effect),"generic reconciliation bypassed managed authority");
        if (e.action == Action.CONFIRM_FAILED)
            require(s.life == Life.RETIRED_FAILED && n.queue.contains(NEW) && has(n,NEW),"failed handoff lost successor");
        if (e.action == Action.ABANDON)
            require(s.effect == Effect.DEFERRED && n.effect == Effect.NONE && n.queue.contains(OLD),"unsafe abandonment");
        if (e.action == Action.RETRY) require(s.effect == n.effect && s.starts == n.starts,"retry changed authority");
        if (e.action == Action.STALE_ATTEMPT || e.action == Action.STALE_DELIVERY)
            require(s.equals(n),"stale authority mutated state");
    }
    static void explore(int capacity, boolean blocked, boolean mutant, boolean pin) {
        State initial=new State(OLD|(blocked?BLOCKER:0),List.of(OLD),0,Effect.NONE,false,Life.NONE,0,0);
        var seen=new LinkedHashMap<State,Prev>(); var todo=new ArrayDeque<State>();
        seen.put(initial,null); todo.add(initial); long transitions=0; State witness=null;
        var coverage=EnumSet.noneOf(Action.class);
        while (!todo.isEmpty()) {
            State s=todo.remove(); invariant(s,capacity);
            if (s.active==OLD && s.effect==Effect.RECORDED && s.life==Life.RETIRED_FAILED && !has(s,NEW)) witness=s;
            for (Edge e:edges(s,capacity,mutant,pin)) {
                transition(s,e); transitions++; coverage.add(e.action);
                if (!seen.containsKey(e.next)) { seen.put(e.next,new Prev(s,e.action)); todo.add(e.next); }
            }
        }
        System.out.println("capacity="+capacity+" blocked="+blocked+" pinned="+pin+" states="+seen.size()+" transitions="+transitions+" actions="+coverage.size());
        if (capacity>=2) {
            require(coverage.contains(Action.CONFIRM_READY)&&coverage.contains(Action.CONFIRM_FAILED),"missing success/failure path");
            if (pin) require(witness==null,"candidate successor pin failed");
            else {
                require(witness!=null,"expected successor-consumption liveness witness missing");
                var trace=new ArrayList<Action>();
                for (State cursor=witness; seen.get(cursor)!=null; cursor=seen.get(cursor).state) trace.add(seen.get(cursor).action);
                Collections.reverse(trace);
                System.out.println("KNOWN_LIVENESS_WITNESS " + trace);
            }
        } else require(!coverage.contains(Action.START) && coverage.contains(Action.ABANDON),"capacity-one semantics");
    }
    public static void main(String[] args) {
        explore(1,false,false,false); explore(2,false,false,false);
        explore(2,true,false,false); explore(3,true,false,false);
        explore(1,false,false,true); explore(2,false,false,true);
        explore(2,true,false,true); explore(3,true,false,true);
        boolean detected=false;
        try { explore(2,false,true,false); }
        catch (AssertionError expected) {
            if (!expected.getMessage().equals("generic reconciliation bypassed managed authority")) throw expected;
            detected=true;
        }
        require(detected,"mutation not detected");
        System.out.println("SUPERVISOR_LIFECYCLE_MODEL_CHECKS="+checks+" (includes mutation detection)");
    }
}

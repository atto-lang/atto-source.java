package dev.oreslang.runtime;

import java.util.*;

/** Differential check of the actual lane against an independent list oracle. */
final class CheckPinnedControlLane {
    static long checks;
    static void check(boolean ok) {
        checks++;
        if (!ok) throw new AssertionError("pin/queue conservation mismatch at check " + checks);
    }
    static void reject(Runnable action) {
        try { action.run(); }
        catch (IllegalStateException expected) { checks++; return; }
        throw new AssertionError("expected rejection");
    }
    static ActorRuntime.ActorId id(int value) { return new ActorRuntime.ActorId(value); }
    static ActorRuntime.ActorFailureNotice notice(int value) {
        return new ActorRuntime.ActorFailureNotice(id(value), value, value);
    }
    static void run(int chains, int seed) {
        var random = new Random(seed);
        var lane = new ActorSupervisorControlLane(2 * chains + 2);
        var queue = new ArrayList<Integer>();
        var pins = new HashMap<Integer,Integer>();
        var attempts = new HashMap<Integer,ActorRuntime.RootControlEffectAttempt>();
        var refs = new HashMap<Integer,ActorRuntime.ActorRef<?>>();
        var failures = new HashMap<Integer,ActorRuntime.ActorFailureNotice>();
        for (int i=1;i<=chains;i++) {
            lane.reserve(id(i),i);
            check(lane.publish(notice(i)));
            queue.add(i);
        }
        int extra1=2*chains+1, extra2=extra1+1;
        lane.reserve(id(extra1),extra1);
        lane.reserve(id(extra2),extra2);
        for (int i=1;i<=chains;i++) {
            var delivery=lane.pollStrictMapped(d->d).orElseThrow();
            check(delivery.notice().actor().value()==queue.removeFirst());
            var attempt=lane.submitDecision(delivery,ActorRuntime.RootControlDecision.RESTART).orElseThrow();
            lane.admitManagedRestart(delivery,attempt);
            int successor=chains+i;
            // Exercise admission spanning observation retry.
            if (random.nextBoolean()) {
                lane.retry(delivery); queue.add(i);
                lane.reserveManagedReplacement(delivery,attempt,id(successor),successor);
            } else {
                lane.reserveManagedReplacement(delivery,attempt,id(successor),successor);
                lane.retry(delivery); queue.add(i);
            }
            reject(()->lane.reserveManagedReplacement(delivery,attempt,id(extra1),extra1));
            var ref=new ActorRuntime.ActorRef<Object>(id(successor),successor);
            attempt.managedRestart.record(ref);
            refs.put(i,ref); attempts.put(i,attempt); pins.put(successor,i);
            if (random.nextBoolean()) {
                var failure=notice(successor); failures.put(successor,failure);
                check(lane.publish(failure)); queue.add(successor);
            }
        }
        // Publish remaining failures and unrelated notices in shuffled order.
        var publish=new ArrayList<Integer>();
        for(int i=chains+1;i<=2*chains;i++) if(!failures.containsKey(i)) publish.add(i);
        publish.add(extra1); publish.add(extra2);
        Collections.shuffle(publish,random);
        for(int i:publish) {
            var failure=notice(i); failures.put(i,failure);
            check(lane.publish(failure)); queue.add(i);
        }
        int reserved=2*chains+2, acknowledged=0, step=0;
        while(!queue.isEmpty()) {
            int expected=queue.stream().filter(i->!pins.containsKey(i)).findFirst().orElseThrow();
            var before=lane.snapshot();
            // Receipt construction failure must leave the pinned prefix intact.
            if(step%5==0) {
                reject(()->lane.pollStrictMapped(d->{throw new IllegalStateException("receipt failed");}));
                check(before.equals(lane.snapshot()));
            }
            var delivery=lane.pollStrictMapped(d->d).orElseThrow();
            check(delivery.notice().actor().value()==expected);
            queue.remove(Integer.valueOf(expected));
            check(lane.snapshot().pending()==queue.size());
            check(lane.snapshot().inFlight()==1);
            check(lane.snapshot().reserved()==reserved);
            if(step++<20 && random.nextInt(3)==0) {
                lane.retry(delivery); queue.add(expected);
                reject(()->lane.ack(delivery));
            } else {
                var attempt=attempts.get(expected);
                if(attempt!=null) {
                    var ref=refs.get(expected);
                    check(lane.pendingEffect(delivery).orElseThrow()==attempt);
                    reject(()->lane.confirmApplied(delivery,attempt));
                    reject(()->lane.confirmFencedNotApplied(delivery,attempt));
                    reject(()->lane.confirmManagedRestart(delivery,attempt,
                            new ActorRuntime.ActorRef<Object>(ref.id(),ref.generation())));
                    if(random.nextBoolean()) {
                        lane.confirmManagedRestartFailure(delivery,attempt,ref,failures.get(ref.id().value()));
                    } else lane.confirmManagedRestart(delivery,attempt,ref);
                    pins.remove(ref.id().value());
                } else lane.ack(delivery);
                reserved--; acknowledged++;
                reject(()->lane.ack(delivery));
            }
            check(lane.snapshot().reserved()==reserved);
            check(lane.snapshot().pending()==queue.size());
            check(lane.snapshot().inFlight()==0);
            check(lane.snapshot().acknowledged()==acknowledged);
        }
        check(pins.isEmpty());
        check(lane.snapshot().reserved()==0);
        check(lane.pollStrictMapped(d->d).isEmpty());
    }
    public static void main(String[] args) {
        for(int chains=1;chains<=4;chains++) for(int seed=0;seed<1000;seed++) run(chains,seed);
        System.out.println("PINNED_CONTROL_LANE_SCENARIOS=4000 CHECKS="+checks);
    }
}

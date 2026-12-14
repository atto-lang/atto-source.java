package dev.oreslang.runtime;

/** Actual host primitives under a serialized test coordinator. Not production atomic publication. */
public final class ActorUpgradeDualDrainWitness {
    private static final String A = "a".repeat(64), B = "b".repeat(64);
    private static final ActorUpgradeEpochGate.Image V1 = new ActorUpgradeEpochGate.Image(A,A,A,A);
    private static final ActorUpgradeEpochGate.Image V2 = new ActorUpgradeEpochGate.Image(B,A,A,A);
    private static long histories, checks, blocked, committed, aborted;
    private static void require(boolean condition, String detail) {
        checks++;
        if (!condition) throw new AssertionError(detail);
    }
    private static void deny(Runnable op) {
        try { op.run(); } catch (IllegalStateException expected) { return; }
        throw new AssertionError("expected denial");
    }
    // All 24 release orders; both pre-publication abort and successful publication.
    private static void replay(int[] order, boolean abort) {
        try (var gate = new ActorUpgradeEpochGate(7,V1);
             var mail = new LogicalActorProxyMailboxV1(8,16,128)) {
            var l1 = gate.pin(); var l2 = gate.pin();
            mail.admit(new byte[]{1}); mail.admit(new byte[]{2});
            require(mail.pollDispatch().messageSequence()==1,"first dispatch");
            require(mail.pollDispatch().messageSequence()==2,"second dispatch");
            var freeze = mail.freezeDispatchForUpgrade();
            var ticket = gate.prepare(V2);
            mail.admit(new byte[]{3});
            require(mail.pollDispatch()==null,"dispatch frozen");
            deny(gate::pin);
            require(freeze.dispatchWatermark()==2,"fixed watermark");
            int pins=2, outstanding=2;
            for (int i=0;i<=4;i++) {
                require(gate.livePins()==pins,"pins");
                require(mail.snapshot().outstandingMessages()==outstanding,"outstanding");
                require(freeze.drained()==(outstanding==0),"mail drain");
                require(gate.epoch()==1 && mail.snapshot().routeEpoch()==1,"old epochs before publication");
                require(gate.image().equals(V1),"old code before publication");
                require(mail.snapshot().queuedMessages()==1,"queued successor preserved");
                if (pins!=0 || outstanding!=0) {
                    // Independent barriers cannot certify one another. No partial commit.
                    if (pins!=0) require(!gate.publish(ticket),"gate refuses live pins");
                    if (outstanding!=0) deny(freeze::commit);
                    blocked++;
                }
                if (i==4) break;
                switch(order[i]) {
                    case 0 -> { l1.close(); l1.close(); pins--; }
                    case 1 -> { l2.close(); pins--; }
                    case 2 -> { mail.complete(1); outstanding--; deny(()->mail.complete(1)); }
                    case 3 -> { mail.complete(2); outstanding--; deny(()->mail.complete(2)); }
                    default -> throw new AssertionError();
                }
            }
            if (abort) {
                gate.abort(ticket); freeze.rollback();
                require(gate.epoch()==1 && mail.snapshot().routeEpoch()==1,"abort preserves epochs");
                require(gate.image().equals(V1),"abort preserves code");
                aborted++;
            } else {
                // This serialized witness assumes no observers/failures between commits.
                // The real runtime must provide one authoritative publication transaction.
                require(gate.publish(ticket),"publish after dual drain");
                freeze.commit();
                require(gate.epoch()==2 && mail.snapshot().routeEpoch()==2,"aligned epochs");
                require(gate.actorIdentity()==7 && gate.image().equals(V2),"identity and new code");
                committed++;
            }
            deny(()->gate.publish(ticket)); deny(freeze::commit);
            require(!gate.permits(l1) && !gate.permits(l2),"retired leases");
            require(mail.pollDispatch().messageSequence()==3,"queued successor dispatch");
            mail.complete(3);
            require(mail.snapshot().retainedMessages()==0 && mail.snapshot().retainedBytes()==0,"credits restored");
            histories++;
        }
    }
    private static void enumerate(int[] order,int depth,int used) {
        if(depth==4) { replay(order,false); replay(order,true); return; }
        for(int i=0;i<4;i++) if((used&(1<<i))==0) { order[depth]=i; enumerate(order,depth+1,used|(1<<i)); }
    }
    public static void main(String[] args) {
        enumerate(new int[4],0,0);
        require(histories==48 && blocked==192 && committed==24 && aborted==24,"nonvacuity");
        System.out.printf("DUAL_DRAIN_WITNESS_PASS histories=%d blocked=%d committed=%d aborted=%d checks=%d%n",histories,blocked,committed,aborted,checks);
    }
}

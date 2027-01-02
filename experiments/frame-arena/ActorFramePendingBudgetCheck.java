package dev.oreslang.runtime;

final class ActorFramePendingBudgetCheck {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(Class<? extends Throwable> type, Runnable action) {
        try { action.run(); } catch (Throwable failure) {
            if (type.isInstance(failure)) return;
            throw new AssertionError(failure);
        }
        throw new AssertionError("unexpected success");
    }
    private static final class Budget {
        long used;
        boolean denyCharge, denyRefund, denyAllocate;
        int allocations;
        void charge(long n) {
            if (denyCharge || n > 32 - used) throw new IllegalStateException("charge");
            used += n;
        }
        void refund(long n) {
            if (denyRefund || n > used) throw new IllegalStateException("refund");
            used -= n;
        }
        byte[] allocate(int n) {
            check(used >= n); allocations++;
            if (denyAllocate) throw new OutOfMemoryError("injected allocation failure");
            return new byte[n];
        }
    }
    public static void main(String[] args) {
        var owner = ExecutionContext.actor(20,1,30,7,1,0,0).allocationDomain();
        for (int i=0;i<10000;i++) {
            var b = new Budget(); var l = new ActorChargeLedger(24);
            var a = new ActorFrameArena(owner,4,64,l,b::charge,b::refund,b::allocate);
            var e=a.newSynchronousExecution(); var peer=a.newSynchronousExecution();
            var f=a.pushInitialized(e,8,new byte[]{42});
            reject(IllegalStateException.class,()->a.push(e,17));
            b.denyCharge=true;
            reject(IllegalStateException.class,()->a.push(e,8));
            check(b.allocations==1&&b.used==8&&a.pendingBytes()==0);
            b.denyCharge=false; b.denyAllocate=true;
            reject(OutOfMemoryError.class,()->a.push(e,8));
            check(b.allocations==2&&b.used==8&&a.pendingBytes()==0&&a.usedBytes()==8&&!a.isPoisoned());
            check(a.read(e,f,0,1)[0]==42);
            b.denyRefund=true;
            reject(IllegalStateException.class,()->a.push(e,8));
            check(b.allocations==3&&b.used==16&&a.pendingBytes()==8&&a.usedBytes()==8&&a.liveFrames()==1&&a.isPoisoned());
            check(l.used(ActorChargeLedger.Kind.FRAME)==16);
            a.cancel(peer); check(a.pendingBytes()==8&&b.used==16);
            reject(IllegalStateException.class,a::retireQuiesced);
            check(!a.isRetired()&&a.pendingBytes()==8&&b.used==16);
            b.denyRefund=false;
            if ((i&1)==0) a.cancel(e); else a.retireQuiesced();
            a.cancel(e); a.retireQuiesced();
            check(a.isRetired()&&a.pendingBytes()==0&&a.usedBytes()==0&&a.liveFrames()==0&&b.used==0&&l.remaining()==24);
        }
        System.out.println("cycles=10000 actor_runtime_denials=20000 allocation_failures=20000 retained_debt=10000 retirement_failures=10000 settlements=10000 PASS");
    }
}

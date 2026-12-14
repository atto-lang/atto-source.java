package dev.oreslang.runtime;

/** Trusted, task-owned hard work admission. Not compiler instrumentation or
 * a sandbox. Exclusive owner access required, including across redispatch. */
public final class GuestCooperationBudget {
    public static final long MAX_FUEL=100_000_000L, MAX_BLOCK_WEIGHT=128, DISPATCH_WORK_LIMIT=512;
    public enum Admission { Continue, Poll, DispatchFull }
    private long remainingFuel, dispatchWork;
    private int phase;
    public GuestCooperationBudget(long fuel) {
        if(fuel<1||fuel>MAX_FUEL)throw new IllegalArgumentException("invalid logical guest fuel");
        remainingFuel=fuel;
    }
    public long remainingFuel(){return remainingFuel;}
    public void beginDispatch(){dispatchWork=0;}
    public Admission admitOperation(long weight){
        if(weight<1||weight>MAX_BLOCK_WEIGHT)throw new IllegalArgumentException("invalid guest work weight");
        if(weight>remainingFuel)throw new IllegalStateException("logical guest fuel exhausted");
        if(weight>DISPATCH_WORK_LIMIT-dispatchWork)return Admission.DispatchFull;
        remainingFuel-=weight;dispatchWork+=weight;
        long total=phase+weight;phase=(int)(total&127);
        return total>=128?Admission.Poll:Admission.Continue;
    }
}

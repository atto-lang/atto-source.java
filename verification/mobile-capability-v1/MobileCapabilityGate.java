import java.util.concurrent.locks.ReentrantLock;

/** Host-only fixed-capacity reference; never expose owner/ticket authority to guests. */
public final class MobileCapabilityGate {
    public static final int BAD=-1, BUSY=-2, DENIED=0, OK=1;
    private static final long LIMIT=9007199254740991L;
    private final ReentrantLock lock=new ReentrantLock();
    private final Slot[] slots={new Slot(),new Slot()};
    private long highwater;
    private static final class Slot {
        long owner,next;
        int phase,grants,capacity,size;
        final long[] ids=new long[256];
        final int[] caps=new int[256];
    }
    private Slot lookup(int slot,long owner){return slot>=0&&slot<2&&owner!=0&&slots[slot].owner==owner?slots[slot]:null;}
    public int open(int slot,long owner,int capacity,int grants){
        if(slot<0||slot>=2||owner==0||capacity<1||capacity>256||(grants&~31)!=0)return BAD;
        if(!lock.tryLock())return BUSY;
        try{Slot s=slots[slot];if(s.owner!=0||Long.compareUnsigned(owner,highwater)<=0)return DENIED;
            s.owner=owner;s.next=0;s.phase=0;s.grants=grants;s.capacity=capacity;s.size=0;highwater=owner;return OK;
        }finally{lock.unlock();}
    }
    public int issue(int slot,long owner,int cap,long[] out){
        if(cap<0||cap>=5||out==null||out.length<1)return BAD;
        if(!lock.tryLock())return BUSY;
        try{Slot s=lookup(slot,owner);if(s==null||s.phase!=0||(s.grants&(1<<cap))==0||s.size==s.capacity||s.next>=LIMIT)return DENIED;
            long id=s.next++;s.ids[s.size]=id;s.caps[s.size++]=cap;out[0]=id;return OK;
        }finally{lock.unlock();}
    }
    public int finish(int slot,long owner,long id){
        if(!lock.tryLock())return BUSY;
        try{Slot s=lookup(slot,owner);if(s==null||s.phase!=0)return DENIED;
            for(int i=0;i<s.size;i++)if(s.ids[i]==id){for(int j=i+1;j<s.size;j++){s.ids[j-1]=s.ids[j];s.caps[j-1]=s.caps[j];}s.size--;return OK;}return DENIED;
        }finally{lock.unlock();}
    }
    // out[0] is count, followed by ordered cancellation IDs. Caller owns buffer.
    private static void cancel(Slot s,int cap,long[] out){int w=0,n=0;
        for(int i=0;i<s.size;i++)if(cap==5||s.caps[i]==cap)out[++n]=s.ids[i];else{s.ids[w]=s.ids[i];s.caps[w++]=s.caps[i];}
        s.size=w;out[0]=n;
    }
    public int transition(int slot,long owner,int phase,long[] out){
        if(phase<0||phase>3||out==null||out.length<257)return BAD;
        if(!lock.tryLock())return BUSY;
        try{Slot s=lookup(slot,owner);if(s==null||(s.phase==3&&phase!=3))return DENIED;
            s.phase=phase;if(phase!=0)cancel(s,5,out);else out[0]=0;return OK;
        }finally{lock.unlock();}
    }
    public int revoke(int slot,long owner,int cap,long[] out){
        if(cap<0||cap>=5||out==null||out.length<257)return BAD;
        if(!lock.tryLock())return BUSY;
        try{Slot s=lookup(slot,owner);if(s==null)return DENIED;s.grants&=~(1<<cap);cancel(s,cap,out);return OK;
        }finally{lock.unlock();}
    }
    /** Trusted supervisor must attest external quiescence before invoking. */
    public int releaseQuiesced(int slot,long owner){
        if(!lock.tryLock())return BUSY;
        try{Slot s=lookup(slot,owner);if(s==null||s.phase!=3||s.size!=0)return DENIED;s.owner=0;return OK;}
        finally{lock.unlock();}
    }
}

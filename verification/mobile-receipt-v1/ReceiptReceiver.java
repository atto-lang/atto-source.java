import java.util.concurrent.atomic.AtomicBoolean;
/** Process-local host-only receiver; trusted epoch-ordered admission. */
public final class ReceiptReceiver {
    public static final int BAD=-1,BUSY=-2,DENIED=0,OK=1,DUP=2;
    private final AtomicBoolean lock=new AtomicBoolean();
    private final long[] epoch=new long[256],owner=new long[256],ticket=new long[256],value=new long[256];
    private final boolean[] applied=new boolean[256];
    private long high,effects;
    private int find(long e){if(e!=0)for(int i=0;i<256;i++)if(epoch[i]==e)return i;return -1;}
    public int reserve(long e,long o,long t){if(e==0||o==0)return BAD;if(!lock.compareAndSet(false,true))return BUSY;
        try{if(Long.compareUnsigned(e,high)<=0)return DENIED;int free=-1;for(int i=0;i<256;i++){if(epoch[i]==0){if(free<0)free=i;}else if(owner[i]==o&&ticket[i]==t)return DENIED;}if(free<0)return DENIED;
            epoch[free]=e;owner[free]=o;ticket[free]=t;value[free]=0;applied[free]=false;high=e;return OK;
        }finally{lock.set(false);}}
    public int apply(long e,long o,long t,long v){if(!lock.compareAndSet(false,true))return BUSY;
        try{int i=find(e);if(i<0||owner[i]!=o||ticket[i]!=t)return DENIED;if(applied[i])return value[i]==v?DUP:DENIED;
            value[i]=v;applied[i]=true;effects++;return OK;
        }finally{lock.set(false);}}
    /** Caller attests sender confirmed ACK; no timeout-derived removal. */
    public int forget(long e,long o,long t){if(!lock.compareAndSet(false,true))return BUSY;
        try{int i=find(e);if(i<0||!applied[i]||owner[i]!=o||ticket[i]!=t)return DENIED;epoch[i]=0;return OK;}finally{lock.set(false);}}
    public int count(long[] out){if(out==null||out.length<1)return BAD;if(!lock.compareAndSet(false,true))return BUSY;try{out[0]=effects;return OK;}finally{lock.set(false);}}
}

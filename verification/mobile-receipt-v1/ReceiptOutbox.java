import java.util.concurrent.atomic.AtomicBoolean;
/** Host-only reference. All identities use unsigned 64-bit bit patterns. */
public final class ReceiptOutbox {
    public static final int BAD=-1,BUSY=-2,DENIED=0,OK=1;
    private final AtomicBoolean lock=new AtomicBoolean();
    private final long[] epoch=new long[256],owner=new long[256],ticket=new long[256],value=new long[256];
    private final int[] fd=new int[256];
    private final boolean[] closed=new boolean[256];
    private long high;
    private boolean enter(){return lock.compareAndSet(false,true);}
    private int find(long e){if(e!=0)for(int i=0;i<256;i++)if(epoch[i]==e)return i;return -1;}
    public int reserve(long o,long t,int handle,long[] out){
        if(o==0||handle<0||out==null||out.length<1)return BAD;
        if(!enter())return BUSY;
        try{int free=-1;for(int i=0;i<256;i++){if(epoch[i]==0){if(free<0)free=i;}else if((!closed[i]&&fd[i]==handle)||(owner[i]==o&&ticket[i]==t))return DENIED;}
            if(free<0||high==-1L)return DENIED;
            epoch[free]=++high;owner[free]=o;ticket[free]=t;value[free]=0;fd[free]=handle;closed[free]=false;out[0]=high;return OK;
        }finally{lock.set(false);}
    }
    public int closed(long e,long v){if(!enter())return BUSY;try{int i=find(e);if(i<0||closed[i])return DENIED;value[i]=v;closed[i]=true;return OK;}finally{lock.set(false);}}
    public int peek(long e,long[] out){if(out==null||out.length<4)return BAD;if(!enter())return BUSY;try{int i=find(e);if(i<0||!closed[i])return DENIED;out[0]=epoch[i];out[1]=owner[i];out[2]=ticket[i];out[3]=value[i];return OK;}finally{lock.set(false);}}
    public int ack(long e,long o,long t){if(!enter())return BUSY;try{int i=find(e);if(i<0||!closed[i]||owner[i]!=o||ticket[i]!=t)return DENIED;epoch[i]=0;return OK;}finally{lock.set(false);}}
}

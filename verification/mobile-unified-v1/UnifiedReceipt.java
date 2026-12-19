import java.util.concurrent.atomic.AtomicBoolean;
/** Process-local host-only fixed-capacity reference; no actual OS calls. */
public final class UnifiedReceipt {
    public static final int BAD=-1,BUSY=-2,DENIED=0,OK=1,DUP=2;
    private static final long LIMIT=9007199254740991L;
    private static final int REQUEST=1,CLAIM=2,DONE=4,TERMINAL=8,CLOSING=16,CLOSED=32,APPLIED=64,ACK=128;
    private final AtomicBoolean lock=new AtomicBoolean();
    private final long[] epoch=new long[256],owner=new long[256],ticket=new long[256],value=new long[256];
    private final int[] fd=new int[256],flags=new int[256];
    private long high,effects;
    private int find(long e){if(e!=0)for(int i=0;i<256;i++)if(epoch[i]==e)return i;return -1;}
    private boolean has(int i,int f){return (flags[i]&f)==f;}
    private boolean enter(){return lock.compareAndSet(false,true);}
    private boolean same(int i,long o,long t){return owner[i]==o&&ticket[i]==t;}
    public int reserve(long o,long t,int handle,long[] out){if(o==0||handle<0||out==null||out.length<1)return BAD;if(!enter())return BUSY;
        try{int free=-1;for(int i=0;i<256;i++){if(epoch[i]==0){if(free<0)free=i;}else if((!has(i,CLOSED)&&fd[i]==handle)||same(i,o,t))return DENIED;}
            if(free<0||high==-1L)return DENIED;epoch[free]=++high;owner[free]=o;ticket[free]=t;value[free]=0;fd[free]=handle;flags[free]=0;out[0]=high;return OK;}finally{lock.set(false);}}
    public int request(long e){if(!enter())return BUSY;try{int i=find(e);if(i<0||has(i,TERMINAL))return DENIED;if(has(i,REQUEST))return DUP;flags[i]|=REQUEST;return OK;}finally{lock.set(false);}}
    public int claim(long e,long[] out){if(out==null||out.length<1)return BAD;if(!enter())return BUSY;try{int i=find(e);if(i<0||!has(i,REQUEST)||has(i,CLAIM)||has(i,TERMINAL))return DENIED;flags[i]|=CLAIM;out[0]=fd[i];return OK;}finally{lock.set(false);}}
    public int done(long e){if(!enter())return BUSY;try{int i=find(e);if(i<0||!has(i,CLAIM))return DENIED;if(has(i,DONE))return DUP;flags[i]|=DONE;return OK;}finally{lock.set(false);}}
    public int terminal(long e,long v){if(v>LIMIT||v< -LIMIT)return BAD;if(!enter())return BUSY;try{int i=find(e);if(i<0)return DENIED;if(has(i,TERMINAL))return value[i]==v?DUP:DENIED;value[i]=v;flags[i]|=TERMINAL;return OK;}finally{lock.set(false);}}
    public int closeClaim(long e,long[] out){if(out==null||out.length<1)return BAD;if(!enter())return BUSY;try{int i=find(e);if(i<0||!has(i,TERMINAL)||has(i,CLOSING)||(has(i,CLAIM)&&!has(i,DONE)))return DENIED;flags[i]|=CLOSING;out[0]=fd[i];return OK;}finally{lock.set(false);}}
    public int closed(long e){if(!enter())return BUSY;try{int i=find(e);if(i<0||!has(i,CLOSING))return DENIED;if(has(i,CLOSED))return DUP;flags[i]|=CLOSED;return OK;}finally{lock.set(false);}}
    public int peek(long e,long[] out){if(out==null||out.length<4)return BAD;if(!enter())return BUSY;try{int i=find(e);if(i<0||!has(i,CLOSED)||has(i,ACK))return DENIED;out[0]=epoch[i];out[1]=owner[i];out[2]=ticket[i];out[3]=value[i];return OK;}finally{lock.set(false);}}
    public int apply(long e,long o,long t,long v){if(!enter())return BUSY;try{int i=find(e);if(i<0||!has(i,CLOSED)||!same(i,o,t)||value[i]!=v)return DENIED;if(has(i,APPLIED))return DUP;flags[i]|=APPLIED;effects++;return OK;}finally{lock.set(false);}}
    public int ack(long e,long o,long t){if(!enter())return BUSY;try{int i=find(e);if(i<0||!has(i,APPLIED)||!same(i,o,t))return DENIED;if(has(i,ACK))return DUP;flags[i]|=ACK;return OK;}finally{lock.set(false);}}
    public int forget(long e,long o,long t){if(!enter())return BUSY;try{int i=find(e);if(i<0||!has(i,ACK)||!same(i,o,t))return DENIED;epoch[i]=0;return OK;}finally{lock.set(false);}}
    public int count(long[] out){if(out==null||out.length<1)return BAD;if(!enter())return BUSY;try{out[0]=effects;return OK;}finally{lock.set(false);}}
}

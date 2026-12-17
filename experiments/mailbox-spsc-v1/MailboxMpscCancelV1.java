import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicInteger;

/** Host-only MPSC reference: cooperative owner settlement, not ActorRuntime. */
public final class MailboxMpscCancelV1 {
    private static final int CAP=8, P=4, N=25_000;
    private static final int FREE=0, RESERVED=1, READY=2, CANCELLED=3;
    private static final long END=-1L; // unsigned UINT64_MAX, never issued
    private static final class Slot { int state, producer, item; long ticket; }
    private static final VarHandle STATE;
    static {
        try { STATE=MethodHandles.lookup().findVarHandle(Slot.class,"state",int.class); }
        catch(ReflectiveOperationException e){ throw new ExceptionInInitializerError(e); }
    }
    private static void require(boolean ok){if(!ok)throw new AssertionError("mailbox invariant");}
    private static final class Queue {
        final Object gate=new Object(); final Slot[] slots=new Slot[CAP];
        final int[][] seen=new int[P][N]; final AtomicInteger started=new AtomicInteger();
        long head,tail; boolean closed; int delivered,cancelled;
        Queue(long start){head=tail=start;for(int i=0;i<CAP;i++)slots[i]=new Slot();}
        Slot slot(long t){return slots[(int)(t & (CAP-1))];}
        // END is never issued; primitive sentinel covers the full admitted unsigned range.
        long reserve(){for(;;){synchronized(gate){
            if(closed||tail==END)return END;
            Slot s=slot(tail);
            if((int)STATE.getAcquire(s)==FREE){long t=tail++;STATE.set(s,RESERVED);return t;}
        }Thread.onSpinWait();}}
        void close(){synchronized(gate){closed=true;}}
        void settle(long t,int p,int i){
            Slot s=slot(t);
            require((int)STATE.getAcquire(s)==RESERVED);
            s.producer=p;s.item=i;s.ticket=t;
            STATE.setRelease(s,i%7==0?CANCELLED:READY);
        }
        void produce(int p){for(int i=0;i<N;i++){
            long t=reserve();if(t==END)return;started.incrementAndGet();
            if((t&7)==0)Thread.yield();
            settle(t,p,i);
        }}
        boolean tryConsume(){
            Slot s=slot(head);int state=(int)STATE.getAcquire(s);
            if(state!=READY&&state!=CANCELLED)return false;
            require(s.ticket==head&&s.producer>=0&&s.producer<P&&s.item>=0&&s.item<N);
            require(seen[s.producer][s.item]==0);
            require((state==CANCELLED)==(s.item%7==0));
            seen[s.producer][s.item]=state==CANCELLED?2:1;
            if(state==CANCELLED)cancelled++;else delivered++;
            head++;STATE.setRelease(s,FREE);return true;
        }
        void consume(){for(;;){
            if(tryConsume())continue;
            synchronized(gate){if(closed&&head==tail)return;}
            Thread.onSpinWait();
        }}
    }
    private static Thread worker(Runnable r){Thread t=new Thread(r);t.setUncaughtExceptionHandler((th,e)->{e.printStackTrace();System.exit(1);});return t;}
    private static void round(boolean early,long start)throws InterruptedException{
        Queue q=new Queue(start);Thread c=worker(q::consume);Thread[] ps=new Thread[P];c.start();
        for(int p=0;p<P;p++){final int id=p;ps[p]=worker(()->q.produce(id));ps[p].start();}
        if(early){require(start==0);while(q.started.get()<1000)Thread.onSpinWait();q.close();}
        for(Thread p:ps)p.join();q.close();c.join();
        int total=q.delivered+q.cancelled;
        require(q.head==q.tail&&q.tail-start==total&&q.started.get()==total&&q.cancelled>0);
        for(int[] row:q.seen){boolean gap=false;for(int value:row){if(value==0)gap=true;else require(!gap);}}
        for(Slot s:q.slots)require((int)STATE.getAcquire(s)==FREE);
        require(q.reserve()==END);
        if(start!=0)require(q.tail==END&&total==17);else if(!early)require(total==P*N);else require(total>=1000&&total<=P*N);
        System.out.printf("early=%d boundary=%d accepted=%d delivered=%d cancelled=%d%n",early?1:0,start==0?0:1,total,q.delivered,q.cancelled);
    }
    // Exercise the actual queue transition methods with a fixed out-of-order publication schedule.
    // Reservation is trusted, unique and settled once; no public ticket authority is claimed.
    private static void forcedCloseDrain(){
        int checks=0;
        for(long start:new long[]{0L, Long.MAX_VALUE-3, END-CAP}){
            for(int headCancelled=0;headCancelled<2;headCancelled++){
                Queue q=new Queue(start);long[] tickets=new long[CAP];
                for(int i=0;i<CAP;i++){tickets[i]=q.reserve();require(tickets[i]==start+i);checks++;}
                for(int i=CAP-1;i>=1;i--)q.settle(tickets[i],0,i+1);
                q.close();require(q.reserve()==END);checks++;
                require(!q.tryConsume()&&q.head==start&&q.delivered==0&&q.cancelled==0);checks++;
                q.settle(tickets[0],0,headCancelled==1?0:1);
                for(int i=0;i<CAP;i++){require(q.tryConsume()&&q.head==start+i+1);checks++;}
                require(!q.tryConsume()&&q.head==q.tail&&q.delivered+q.cancelled==CAP);checks++;
                require(q.cancelled==1+headCancelled);checks++;
                for(Slot slot:q.slots){require((int)STATE.getAcquire(slot)==FREE);checks++;}
            }
        }
        System.out.printf("forced-close-drain rounds=6 checks=%d%n",checks);
    }
    public static void main(String[] args)throws InterruptedException{forcedCloseDrain();for(int r=0;r<3;r++){round(false,0);round(true,0);round(false,END-17);}}
}

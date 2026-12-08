import java.util.concurrent.atomic.AtomicInteger;

/** Host reference only; trusted writers acknowledge quiescence before slot reuse. */
public final class MailboxMpscSupervisorV1 {
    static final int CAP=8, P=4, N=10_000;
    static final int FREE=0, RESERVED=1, WRITING=2, READY=3, CANCELLED=4;
    static final long END=-1L;
    static final class Slot { long ticket,payload; int owner,state; boolean pending; }
    static void check(boolean x){if(!x)throw new AssertionError("mailbox invariant");}
    static long value(long t,int p){return t^((long)p<<32)^0xa5a55a5a12345678L;}
    static final class Queue {
        final Slot[] slots=new Slot[CAP]; final AtomicInteger started=new AtomicInteger();
        long head,tail; boolean closed; int admitted,delivered,cancelled,immediate,deferred;
        Queue(long start){head=tail=start;for(int i=0;i<CAP;i++)slots[i]=new Slot();}
        Slot slot(long t){return slots[(int)(t&(CAP-1))];}
        boolean exact(Slot s,long t,int p){return s.state!=FREE&&s.ticket==t&&s.owner==p;}
        long reserve(int p){for(;;){synchronized(this){
            if(closed||tail==END)return END;
            if(tail-head<CAP){Slot s=slot(tail);check(s.state==FREE);long t=tail++;s.ticket=t;s.owner=p;s.pending=false;s.state=RESERVED;admitted++;return t;}
        }Thread.onSpinWait();}}
        synchronized boolean begin(long t,int p){Slot s=slot(t);if(!exact(s,t,p)||s.state!=RESERVED)return false;s.state=WRITING;return true;}
        synchronized boolean finish(long t,int p){Slot s=slot(t);if(!exact(s,t,p)||s.state!=WRITING)return false;s.state=s.pending?CANCELLED:READY;return true;}
        synchronized int revoke(long t,int p){Slot s=slot(t);if(!exact(s,t,p))return 0;
            if(s.state==RESERVED){s.state=CANCELLED;immediate++;return 1;}
            if(s.state==WRITING){if(!s.pending){s.pending=true;deferred++;}return 2;}return 0;}
        synchronized int drain(){if(head==tail)return closed?-1:0;Slot s=slot(head);check(s.ticket==head);
            if(s.state!=READY&&s.state!=CANCELLED)return 0;
            if(s.state==READY){check(s.payload==value(s.ticket,s.owner));delivered++;}else cancelled++;
            s.state=FREE;s.pending=false;head++;return 1;}
        synchronized void close(){closed=true;}
        void produce(int p){for(int i=0;i<N;i++){long t=reserve(p);if(t==END)return;started.incrementAndGet();if((t&3)==0)Thread.yield();if(!begin(t,p))continue;slot(t).payload=value(t,p);if((t&3)==1)Thread.yield();check(finish(t,p));}}
        void consume(){int r;while((r=drain())>=0){if(r==0)Thread.onSpinWait();}}
        void supervise(){for(;;){synchronized(this){if(closed&&head==tail)return;for(long t=head;t!=tail;t++){Slot s=slot(t);if(Long.remainderUnsigned(t,3)==0)revoke(t,s.owner);}}Thread.yield();}}
        void audit(){check(head==tail&&admitted==delivered+cancelled&&cancelled==immediate+deferred);for(Slot s:slots)check(s.state==FREE);}
    }
    static Thread worker(Runnable r){Thread t=new Thread(r);t.setUncaughtExceptionHandler((th,e)->{e.printStackTrace();System.exit(1);});return t;}
    static void deterministic(){Queue q=new Queue(0);long a=q.reserve(0),b=q.reserve(1);check(q.begin(a,0));check(q.revoke(a,1)==0&&q.revoke(a,0)==2&&q.revoke(a,0)==2);check(q.revoke(b,1)==1&&!q.begin(b,1)&&q.drain()==0);q.slot(a).payload=value(a,0);check(q.finish(a,0)&&q.drain()==1&&q.drain()==1);
        for(int i=0;i<CAP;i++){long t=q.reserve(2);check(q.begin(t,2));q.slot(t).payload=value(t,2);check(q.finish(t,2)&&q.drain()==1);}check(q.revoke(a,0)==0&&!q.begin(a,0)&&!q.finish(a,0));q.close();check(q.reserve(0)==END);q.audit();System.out.println("deterministic revocation and reuse PASS");}
    static void run(boolean early,long start)throws InterruptedException{Queue q=new Queue(start);Thread c=worker(q::consume),s=worker(q::supervise);Thread[] ps=new Thread[P];c.start();s.start();for(int i=0;i<P;i++){final int p=i;ps[i]=worker(()->q.produce(p));ps[i].start();}if(early){while(q.started.get()<500)Thread.onSpinWait();q.close();}for(Thread p:ps)p.join();q.close();c.join();s.join();q.audit();check(q.tail-start==q.admitted&&q.admitted==q.started.get());if(start!=0)check(q.tail==END&&q.admitted==17);else if(!early)check(q.admitted==P*N);else check(q.admitted>=500);System.out.printf("early=%d boundary=%d admitted=%d delivered=%d cancelled=%d immediate=%d deferred=%d%n",early?1:0,start==0?0:1,q.admitted,q.delivered,q.cancelled,q.immediate,q.deferred);}
    public static void main(String[] args)throws InterruptedException{deterministic();for(int i=0;i<3;i++){run(false,0);run(true,0);run(false,END-17);}}
}

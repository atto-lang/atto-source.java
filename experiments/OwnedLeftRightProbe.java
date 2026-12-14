import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

// HOST_ONLY: immutable scalar snapshots, fixed trusted reader slots.
public final class OwnedLeftRightProbe {
    private record Cell(long revision,long value) {}
    static final class Snapshot {
        private final Object owner;
        private final Cell cell;
        private Snapshot(Object owner,Cell cell){this.owner=owner;this.cell=cell;}
        long revision(){return cell.revision();}
        long value(){return cell.value();}
    }
    enum Publish {PUBLISHED,FOREIGN,STALE,EXHAUSTED,REPAIR_PENDING,BUSY}
    enum Step {IDLE,WAITING,REPAIRED,BUSY}
    static final class Store {
        private final Object identity=new Object();
        private final Cell[] cells;
        private final AtomicLongArray tickets=new AtomicLongArray(2);
        private final AtomicInteger active=new AtomicInteger();
        private final AtomicBoolean gate=new AtomicBoolean();
        private boolean pending,watching;
        private int old,cursor;
        private long observed;
        Store(long revision,long value){Cell c=new Cell(revision,value);cells=new Cell[]{c,c};}
        Snapshot read(int id){
            if(id<0||id>=tickets.length())return null;
            long t=tickets.get(id);
            if((t&1)!=0||Long.compareUnsigned(t,-2L)>=0||!tickets.compareAndSet(id,t,t+1))return null;
            try{return new Snapshot(identity,cells[active.get()]);}finally{tickets.set(id,t+2);}
        }
        Publish publish(Snapshot expected,long value){
            if(expected==null||expected.owner!=identity)return Publish.FOREIGN;
            if(!gate.compareAndSet(false,true))return Publish.BUSY;
            try{
                int a=active.get();long r=cells[a].revision();
                if(expected.revision()!=r)return Publish.STALE;
                if(r==-1L)return Publish.EXHAUSTED;
                if(pending)return Publish.REPAIR_PENDING;
                old=a;cursor=0;watching=false;cells[1-a]=new Cell(r+1,value);
                pending=true;active.set(1-a);return Publish.PUBLISHED;
            }finally{gate.set(false);}
        }
        Step step(){
            if(!gate.compareAndSet(false,true))return Step.BUSY;
            try{
                if(!pending)return Step.IDLE;
                while(cursor<tickets.length()){
                    if(!watching){observed=tickets.get(cursor);watching=true;}
                    if((observed&1)!=0&&tickets.get(cursor)==observed)return Step.WAITING;
                    cursor++;watching=false;
                }
                cells[old]=cells[1-old];pending=false;return Step.REPAIRED;
            }finally{gate.set(false);}
        }
    }
    static void check(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        Store a=new Store(0,0),b=new Store(0,0);Snapshot t=a.read(0);
        check(b.publish(t,99)==Publish.FOREIGN&&a.publish(null,99)==Publish.FOREIGN);
        check(a.publish(t,1)==Publish.PUBLISHED&&a.publish(t,2)==Publish.STALE);
        Snapshot fresh=a.read(0);check(a.publish(fresh,0)==Publish.REPAIR_PENDING);
        check(a.step()==Step.REPAIRED&&a.publish(fresh,0)==Publish.PUBLISHED);
        check(a.step()==Step.REPAIRED&&a.publish(t,9)==Publish.STALE);
        Snapshot retired=new Store(0,0).read(0);
        check(new Store(0,0).publish(retired,8)==Publish.FOREIGN);
        Store edge=new Store(-2L,7);check(edge.publish(edge.read(0),8)==Publish.PUBLISHED);
        check(edge.step()==Step.REPAIRED&&edge.publish(edge.read(0),9)==Publish.EXHAUSTED&&edge.read(0).value()==8);
        Store counter=new Store(0,0);ExecutorService pool=Executors.newFixedThreadPool(2);
        try{
            var tasks=new java.util.ArrayList<Future<?>>();
            for(int id=0;id<2;id++){final int slot=id;tasks.add(pool.submit(()->{
                for(int i=0;i<10000;i++){
                    for(;;){Snapshot v=counter.read(slot);check(v!=null&&v.value()==v.revision());
                        Publish p=counter.publish(v,v.value()+1);if(p==Publish.PUBLISHED)break;
                        check(p==Publish.STALE||p==Publish.REPAIR_PENDING||p==Publish.BUSY);counter.step();Thread.yield();
                    }counter.step();
                }
            }));}
            for(var f:tasks)f.get(30,TimeUnit.SECONDS);
            counter.step();Snapshot end=counter.read(0);check(end.revision()==20000&&end.value()==20000&&counter.read(2)==null);
        }finally{pool.shutdownNow();}
        System.out.println("PASS: foreign and retired store, ABA, exhaustion, 20000 increments");
    }
}

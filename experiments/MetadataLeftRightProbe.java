import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

// HOST_ONLY: immutable four-entry metadata snapshots, fixed trusted reader slots.
public final class MetadataLeftRightProbe {
    private record Entry(long key,long value) {}
    private record Cell(long revision,java.util.List<Entry> table) {}
    private static boolean valid(java.util.List<Entry> table){
        if(table.size()!=4)return false;
        long prev=0;boolean ended=false;
        for(Entry e:table){
            if(e.key()==0){if(e.value()!=0)return false;ended=true;}
            else if(ended||Long.compareUnsigned(e.key(),prev)<=0)return false;
            else prev=e.key();
        }
        return true;
    }
    static final class Snapshot {
        private final Object owner;
        private final Cell cell;
        private Snapshot(Object owner,Cell cell){this.owner=owner;this.cell=cell;}
        long revision(){return cell.revision();}
        java.util.List<Entry> table(){return cell.table();}
    }
    enum Publish {PUBLISHED,FOREIGN,STALE,EXHAUSTED,REPAIR_PENDING,BUSY,INVALID}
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
        Store(long revision,java.util.List<Entry> table){var copy=java.util.List.copyOf(table);if(!valid(copy))throw new IllegalArgumentException();Cell c=new Cell(revision,copy);cells=new Cell[]{c,c};}
        Snapshot read(int id){
            if(id<0||id>=tickets.length())return null;
            long t=tickets.get(id);
            if((t&1)!=0||Long.compareUnsigned(t,-2L)>=0||!tickets.compareAndSet(id,t,t+1))return null;
            try{return new Snapshot(identity,cells[active.get()]);}finally{tickets.set(id,t+2);}
        }
        Publish publish(Snapshot expected,java.util.List<Entry> table){
            if(expected==null||expected.owner!=identity)return Publish.FOREIGN;
            if(table==null||table.size()!=4)return Publish.INVALID;
            java.util.List<Entry> copy;
            try{copy=java.util.List.copyOf(table);}catch(NullPointerException ex){return Publish.INVALID;}
            if(!valid(copy))return Publish.INVALID;
            if(!gate.compareAndSet(false,true))return Publish.BUSY;
            try{
                int a=active.get();long r=cells[a].revision();
                if(expected.revision()!=r)return Publish.STALE;
                if(r==-1L)return Publish.EXHAUSTED;
                if(pending)return Publish.REPAIR_PENDING;
                old=a;cursor=0;watching=false;cells[1-a]=new Cell(r+1,copy);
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
        var zero=new Entry(0,0);var empty=java.util.List.of(zero,zero,zero,zero);
        var initial=java.util.List.of(new Entry(1,0),new Entry(2,~0L),new Entry(3,0),new Entry(4,~0L));
        Store a=new Store(0,empty),b=new Store(0,empty);Snapshot t=a.read(0);
        check(b.publish(t,initial)==Publish.FOREIGN);
        for(var bad:java.util.List.of(java.util.List.of(new Entry(1,2),new Entry(1,3),zero,zero),java.util.List.of(new Entry(2,1),new Entry(1,1),zero,zero),java.util.List.of(new Entry(0,1),zero,zero,zero),java.util.List.of(zero,new Entry(1,1),zero,zero),java.util.List.of(zero),java.util.List.of(new Entry(1,1),new Entry(2,2),new Entry(3,3),new Entry(4,4),new Entry(5,5)))){
            check(a.publish(t,bad)==Publish.INVALID&&a.read(0).table().equals(empty));
        }
        // Keys are uint64 identities, matching the native/.NET probe.
        // Zero remains reserved; signed Java ordering must not reject high keys.
        var high=java.util.List.of(new Entry(1,0),new Entry(Long.MIN_VALUE,7),new Entry(-1L,9),zero);
        Store highKeys=new Store(0,empty);
        check(highKeys.publish(highKeys.read(0),high)==Publish.PUBLISHED);
        check(highKeys.read(0).table().equals(high));
        check(highKeys.step()==Step.REPAIRED);
        check(highKeys.publish(highKeys.read(0),java.util.List.of(new Entry(-1L,9),new Entry(Long.MIN_VALUE,7),zero,zero))==Publish.INVALID);
        var mutable=new java.util.ArrayList<>(initial);
        check(a.publish(t,mutable)==Publish.PUBLISHED);mutable.clear();
        Snapshot fresh=a.read(0);check(fresh.table().equals(initial));
        try{fresh.table().clear();throw new AssertionError();}catch(UnsupportedOperationException expected){}
        check(a.publish(fresh,empty)==Publish.REPAIR_PENDING);
        check(a.step()==Step.REPAIRED&&a.publish(fresh,empty)==Publish.PUBLISHED);
        check(a.step()==Step.REPAIRED&&a.publish(t,initial)==Publish.STALE);
        var unsigned=java.util.List.of(new Entry(1,1),new Entry(Long.MIN_VALUE,2),new Entry(-1L,3),zero);
        Store unsignedStore=new Store(0,empty);check(unsignedStore.publish(unsignedStore.read(0),unsigned)==Publish.PUBLISHED&&unsignedStore.read(0).table().equals(unsigned));
        Store edge=new Store(-1L,empty);check(edge.publish(edge.read(0),initial)==Publish.EXHAUSTED);
        Store counter=new Store(0,initial);ExecutorService pool=Executors.newFixedThreadPool(2);
        try{
            var tasks=new java.util.ArrayList<Future<?>>();
            for(int id=0;id<2;id++){final int slot=id;tasks.add(pool.submit(()->{
                for(int i=0;i<5000;i++){
                    for(;;){
                        Snapshot v=counter.read(slot);check(v!=null&&v.table().size()==4);
                        var next=new java.util.ArrayList<>(v.table());
                        check(next.get(1).value()==~next.get(0).value()&&next.get(3).value()==~next.get(2).value());
                        int k=slot*2;long n=next.get(k).value()+1;
                        next.set(k,new Entry(k+1,n));next.set(k+1,new Entry(k+2,~n));
                        Publish p=counter.publish(v,next);if(p==Publish.PUBLISHED)break;
                        check(p==Publish.STALE||p==Publish.REPAIR_PENDING||p==Publish.BUSY);counter.step();Thread.yield();
                    }counter.step();
                }
            }));}
            for(var f:tasks)f.get(30,TimeUnit.SECONDS);
            counter.step();Snapshot end=counter.read(0);
            check(end.revision()==10000&&end.table().equals(java.util.List.of(new Entry(1,5000),new Entry(2,~5000L),new Entry(3,5000),new Entry(4,~5000L))));
        }finally{pool.shutdownNow();}
        System.out.println("PASS: Java metadata batch, detached immutable input, malformed tables and 10000 updates");
    }
}

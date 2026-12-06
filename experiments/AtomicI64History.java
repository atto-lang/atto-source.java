// Bounded observed-history parity with Forge #897; actual Java host cell only.
import dev.oreslang.runtime.AtomicI64Cell;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
public final class AtomicI64History {
    enum Status { OK, INVALID, OVERFLOW, MISMATCH }
    record Receipt(Status status,long value) {}
    record Req(int op,long a,long b,int order,int fail) {}
    record Step(Receipt receipt,long next) {}
    static final Req LOAD=new Req(0,0,0,4,4);
    static final class Event {
        Req q=LOAD; int start,end; Receipt r=new Receipt(Status.OK,0);
    }
    static void require(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    static Receipt rec(Status status,long v){return new Receipt(status,v);}
    static Step oracle(long v,Req q){
        int o=q.order(),f=q.fail(),op=q.op();
        int[] mask={1,3,1,3,19};
        boolean valid=switch(op){
            case 0 -> o==0||o==1||o==4;
            case 1 -> o==0||o==2||o==4;
            case 3 -> o>=0&&o<=4&&f>=0&&f<=4&&((mask[o]>>>f)&1)!=0;
            default -> o>=0&&o<=4;
        };
        if(!valid)return new Step(rec(Status.INVALID,0),v);
        long next=v;
        switch(op){
            case 0: break;
            case 1: case 2: next=q.a();break;
            case 3: if(v!=q.a())return new Step(rec(Status.MISMATCH,v),v);next=q.b();break;
            case 4: case 5:
                BigInteger wide=BigInteger.valueOf(v);
                wide=op==4?wide.add(BigInteger.valueOf(q.a())):wide.subtract(BigInteger.valueOf(q.a()));
                if(wide.bitLength()>63)return new Step(rec(Status.OVERFLOW,0),v);
                next=wide.longValue();break;
            case 6: next=v&q.a();break;
            case 7: next=v|q.a();break;
            case 8: next=v^q.a();break;
            default: throw new AssertionError("operation");
        }
        return new Step(rec(Status.OK,op==1?0:v),next);
    }
    static Receipt call(AtomicI64Cell c,Req q){
        try{
            long v=switch(q.op()){
                case 0 -> c.load(q.order());
                case 1 -> {c.store(q.a(),q.order());yield 0;}
                case 2 -> c.swap(q.a(),q.order());
                case 4 -> c.fetch_add(q.a(),q.order());
                case 5 -> c.fetch_sub(q.a(),q.order());
                case 6 -> c.fetch_and(q.a(),q.order());
                case 7 -> c.fetch_or(q.a(),q.order());
                case 8 -> c.fetch_xor(q.a(),q.order());
                case 3 -> 0;
                default -> throw new AssertionError("operation");
            };
            if(q.op()==3){var r=c.compare_exchange(q.a(),q.b(),q.order(),q.fail());return rec(r.exchanged()?Status.OK:Status.MISMATCH,r.observed());}
            return rec(Status.OK,v);
        }catch(IllegalArgumentException e){return rec(Status.INVALID,0);}
         catch(ArithmeticException e){return rec(Status.OVERFLOW,0);}
    }
    static boolean dfs(Event[] h,int[] pred,int done,long v,long fin){
        if(done==63)return v==fin;
        for(int i=0;i<6;i++){int bit=1<<i;if((done&bit)!=0||(pred[i]&~done)!=0)continue;
            Step s=oracle(v,h[i].q);if(s.receipt().equals(h[i].r)&&dfs(h,pred,done|bit,s.next(),fin))return true;}
        return false;
    }
    static boolean linear(Event[] h,long initial,long fin){
        int[] pred=new int[6];for(int i=0;i<6;i++){require(h[i].start<h[i].end,"interval");for(int j=0;j<6;j++)if(h[j].end<h[i].start)pred[i]|=1<<j;}
        return dfs(h,pred,0,initial,fin);
    }
    static Event[] empty(){Event[] h=new Event[6];for(int i=0;i<6;i++){h[i]=new Event();h[i].start=2*i;h[i].end=2*i+1;}return h;}
    static void controls(){
        Event[] h=empty();require(linear(h,0,0),"valid");
        h[0].q=new Req(1,42,0,4,4);require(!linear(h,0,0),"lost store");
        h[0].q=new Req(4,1,0,4,4);require(!linear(h,0,0),"lost add");
        h[0].q=LOAD;h[0].r=rec(Status.OK,42);h[1].q=new Req(1,42,0,4,4);
        for(int i=2;i<6;i++)h[i].r=rec(Status.OK,42);
        require(!linear(h,0,42),"real-time order");h[0].end=4;require(linear(h,0,42),"overlap");
        h=empty();for(Event e:h)e.r=rec(Status.OK,Long.MAX_VALUE);
        h[0].q=new Req(4,1,0,4,4);h[0].r=rec(Status.OVERFLOW,0);require(linear(h,Long.MAX_VALUE,Long.MAX_VALUE),"overflow");
        h[0].r=rec(Status.OK,Long.MAX_VALUE);require(!linear(h,Long.MAX_VALUE,Long.MIN_VALUE),"wrap");
        System.out.println("ORACLE_CONTROLS_PASS valid=3 mutations=4");
    }
    static long seed=0x9e3779b97f4a7c15L;
    static int rand(int n){seed^=seed<<13;seed^=seed>>>7;seed^=seed<<17;return (int)Long.remainderUnsigned(seed,n);}
    public static void main(String[] args)throws Exception{
        controls();long[] vals={Long.MIN_VALUE,Long.MIN_VALUE+1,-1,0,1,Long.MAX_VALUE-1,Long.MAX_VALUE};
        int[] ops=new int[9],statuses=new int[4];int overlaps=0;
        ExecutorService pool=Executors.newFixedThreadPool(3);
        try{for(int round=0;round<420;round++){
            long initial=vals[round%7];var cell=new AtomicI64Cell(initial);Event[] h=empty();
            for(Event e:h){int op=rand(9);long a=vals[rand(7)],b=vals[rand(7)];int o=round%5==0?rand(7)-1:4,f=round%5==0?rand(7)-1:4;e.q=new Req(op,a,b,o,f);ops[op]++;}
            var gate=new CyclicBarrier(3);var clock=new AtomicInteger();var fs=new java.util.ArrayList<Future<?>>();
            for(int i=0;i<3;i++){final int index=i*2;fs.add(pool.submit(()->{for(int j=index;j<index+2;j++){gate.await(5,TimeUnit.SECONDS);Event e=h[j];e.start=clock.getAndIncrement();e.r=call(cell,e.q);e.end=clock.getAndIncrement();}return null;}));}
            for(Future<?> f:fs)f.get(10,TimeUnit.SECONDS);
            long fin=cell.load(4);require(linear(h,initial,fin),"history round "+round+" initial="+initial+" final="+fin+" "+Arrays.toString(Arrays.stream(h).map(e->e.q+" "+e.start+" "+e.end+" "+e.r).toArray()));
            for(int i=0;i<6;i++){statuses[h[i].r.status().ordinal()]++;for(int j=i+1;j<6;j++)if(h[i].start<h[j].end&&h[j].start<h[i].end)overlaps++;}
        }}finally{pool.shutdownNow();require(pool.awaitTermination(5,TimeUnit.SECONDS),"worker termination");}
        require(Arrays.stream(ops).allMatch(x->x>0),"operation coverage");require(Arrays.stream(statuses).allMatch(x->x>0),"receipt coverage");
        System.out.println("JAVA_HISTORY_PASS histories=420 operations=2520 overlapping_pairs="+overlaps+" statuses="+Arrays.toString(statuses));
    }
}

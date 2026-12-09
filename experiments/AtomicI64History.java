// Host-only SC/invalid-order observed histories, not JMM weak-memory proof.
import dev.oreslang.runtime.AtomicI64Cell;
import java.math.BigInteger;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class AtomicI64History {
    record Req(int op,long a,long b,int order,int fail){}
    record Receipt(int status,long value){}
    record Event(Req q,int begin,int end,Receipt receipt){}
    record Step(Receipt receipt,long next){}
    static final long[] V={Long.MIN_VALUE,Long.MIN_VALUE+1,-1,0,1,Long.MAX_VALUE-1,Long.MAX_VALUE};
    static final BigInteger LO=BigInteger.valueOf(Long.MIN_VALUE),HI=BigInteger.valueOf(Long.MAX_VALUE);
    static void require(boolean b,String why){if(!b)throw new AssertionError(why);}
    static Receipt ok(long v){return new Receipt(0,v);}
    static Step step(long x,Req q){
        int o=q.order(),f=q.fail();
        boolean valid=switch(q.op()){
            case 0 -> o==0||o==1||o==4;
            case 1 -> o==0||o==2||o==4;
            case 3 -> o>=0&&o<=4&&f>=0&&f<=4&&((new int[]{1,3,1,3,19}[o]>>f)&1)!=0;
            default -> o>=0&&o<=4;
        };
        if(!valid)return new Step(new Receipt(2,0),x);
        return switch(q.op()){
            case 0 -> new Step(ok(x),x);
            case 1 -> new Step(ok(0),q.a());
            case 2 -> new Step(ok(x),q.a());
            case 3 -> x==q.a()?new Step(ok(x),q.b()):new Step(new Receipt(1,x),x);
            case 4,5 -> {
                BigInteger a=BigInteger.valueOf(x),b=BigInteger.valueOf(q.a());
                BigInteger z=q.op()==4?a.add(b):a.subtract(b);
                yield z.compareTo(LO)<0||z.compareTo(HI)>0?new Step(new Receipt(3,0),x):new Step(ok(x),z.longValueExact());
            }
            case 6 -> new Step(ok(x),x&q.a());
            case 7 -> new Step(ok(x),x|q.a());
            case 8 -> new Step(ok(x),x^q.a());
            default -> throw new AssertionError("unknown op");
        };
    }
    static Receipt actual(AtomicI64Cell c,Req q){
        try{
            return switch(q.op()){
                case 0 -> ok(c.load(q.order()));
                case 1 -> {c.store(q.a(),q.order());yield ok(0);}
                case 2 -> ok(c.swap(q.a(),q.order()));
                case 3 -> {var a=c.compare_exchange(q.a(),q.b(),q.order(),q.fail());yield new Receipt(a.exchanged()?0:1,a.observed());}
                case 4 -> ok(c.fetch_add(q.a(),q.order()));
                case 5 -> ok(c.fetch_sub(q.a(),q.order()));
                case 6 -> ok(c.fetch_and(q.a(),q.order()));
                case 7 -> ok(c.fetch_or(q.a(),q.order()));
                case 8 -> ok(c.fetch_xor(q.a(),q.order()));
                default -> throw new AssertionError("unknown op");
            };
        }catch(IllegalArgumentException e){return new Receipt(2,0);}
        catch(ArithmeticException e){return new Receipt(3,0);}
    }
    static boolean search(Event[] h,int[] p,int done,long x,long end){
        if(done==63)return x==end;
        for(int i=0;i<6;i++){
            int bit=1<<i;if((done&bit)!=0||(p[i]&~done)!=0)continue;
            Step s=step(x,h[i].q());
            if(s.receipt().equals(h[i].receipt())&&search(h,p,done|bit,s.next(),end))return true;
        }
        return false;
    }
    static boolean valid(Event[] h,long initial,long end){
        if(h==null||h.length!=6)return false;
        int[] begins=new int[6],ends=new int[6],p=new int[6];
        for(int i=0;i<6;i++){if(h[i]==null)return false;begins[i]=h[i].begin();ends[i]=h[i].end();}
        if(!AtomicHistoryClock.valid(begins,ends))return false;
        for(int i=0;i<6;i++)for(int j=0;j<6;j++)if(h[j].end()<h[i].begin())p[i]|=1<<j;
        return search(h,p,0,initial,end);
    }
    static void controls(){
        Req load=new Req(0,0,0,4,4);Event[] h=new Event[6];
        for(int i=0;i<6;i++)h[i]=new Event(load,2*i,2*i+1,ok(0));
        require(valid(h,0,0),"valid");
        h[0]=new Event(new Req(1,42,0,4,4),0,1,ok(0));require(!valid(h,0,0),"lost store");
        h[0]=new Event(new Req(4,1,0,4,4),0,1,ok(0));require(!valid(h,0,0),"lost add");
        h[0]=new Event(load,0,1,ok(42));h[1]=new Event(new Req(1,42,0,4,4),2,3,ok(0));
        for(int i=2;i<6;i++)h[i]=new Event(load,2*i,2*i+1,ok(42));
        require(!valid(h,0,42),"real time");h[0]=new Event(load,0,3,ok(42));h[1]=new Event(new Req(1,42,0,4,4),1,2,ok(0));require(valid(h,0,42),"overlap");
        h[0]=new Event(load,0,4,ok(42));require(!valid(h,0,42),"duplicate clock");
        h[0]=new Event(load,0,12,ok(42));require(!valid(h,0,42),"out-of-range clock");
        for(int i=0;i<6;i++)h[i]=new Event(load,2*i,2*i+1,ok(Long.MAX_VALUE));
        Req add=new Req(4,1,0,4,4);
        h[0]=new Event(add,0,1,new Receipt(3,0));require(valid(h,Long.MAX_VALUE,Long.MAX_VALUE),"overflow");
        h[0]=new Event(add,0,1,ok(Long.MAX_VALUE));require(!valid(h,Long.MAX_VALUE,Long.MIN_VALUE),"wrap");
        System.out.println("JAVA_HISTORY_CONTROLS_PASS valid=3 mutations=6");
    }
    static long seed=0x9e3779b97f4a7c15L;
    static long rand(){seed^=seed<<13;seed^=seed>>>7;seed^=seed<<17;return seed;}
    static int next(int n){return (int)Long.remainderUnsigned(rand(),n);}
    static void exhaustiveSequences(){
        Req[] requests={new Req(0,0,0,4,4),
            new Req(0,0,0,-1,4),
            new Req(0,0,0,2,4),
            new Req(1,0,0,4,4),
            new Req(1,Long.MIN_VALUE,0,4,4),
            new Req(1,Long.MAX_VALUE,0,4,4),
            new Req(1,17,0,1,4),
            new Req(2,0,0,4,4),
            new Req(2,Long.MAX_VALUE,0,4,4),
            new Req(2,17,0,5,4),
            new Req(3,0,1,4,4),
            new Req(3,Long.MAX_VALUE,Long.MIN_VALUE,4,4),
            new Req(3,Long.MIN_VALUE,Long.MAX_VALUE,4,4),
            new Req(3,0,17,0,4),
            new Req(4,1,0,4,4),
            new Req(4,-1,0,4,4),
            new Req(4,Long.MIN_VALUE,0,4,4),
            new Req(4,Long.MAX_VALUE,0,4,4),
            new Req(4,1,0,-1,4),
            new Req(5,1,0,4,4),
            new Req(5,-1,0,4,4),
            new Req(5,Long.MIN_VALUE,0,4,4),
            new Req(5,Long.MAX_VALUE,0,4,4),
            new Req(5,1,0,5,4),
            new Req(6,Long.MIN_VALUE,0,4,4),
            new Req(6,0,0,4,4),
            new Req(7,Long.MAX_VALUE,0,4,4),
            new Req(7,-1,0,4,4),
            new Req(8,-1,0,4,4),
            new Req(8,Long.MIN_VALUE,0,4,4),
            new Req(6,17,0,5,4),
            new Req(8,17,0,-1,4)};
        int histories=0,transitions=0;int[] statuses=new int[4];
        for(long initial:V)for(Req a:requests)for(Req b:requests)for(Req c:requests){
            var cell=new AtomicI64Cell(initial);long state=initial;
            for(Req q:new Req[]{a,b,c}){
                Step expected=step(state,q);Receipt got=actual(cell,q);
                if(!got.equals(expected.receipt())||cell.load()!=expected.next())throw new AssertionError("sequence initial="+initial+" state="+state+" request="+q+" expected="+expected+" got="+got);
                statuses[got.status()]++;state=expected.next();transitions++;
            }
            histories++;
        }
        require(histories==229376&&transitions==688128,"sequence census");
        for(int n:statuses)require(n>0,"sequence status coverage");
        System.out.println("JAVA_EXHAUSTIVE_SEQUENCE_PASS histories="+histories+" transitions="+transitions+" statuses="+java.util.Arrays.toString(statuses));
    }
    public static void main(String[] args)throws Exception{
        controls();exhaustiveSequences();int[] ops=new int[9],statuses=new int[4];int overlaps=0,forcedPairs=0,naturalPairs=0;
        var pool=Executors.newFixedThreadPool(3);
        try{
            for(int round=0;round<420;round++){
                final boolean force=round%5==0;long initial=V[round%7];var cell=new AtomicI64Cell(initial);
                var gate=new CyclicBarrier(3);var clock=new AtomicInteger();Req[] req=new Req[6];Event[] h=new Event[6];
                for(int i=0;i<6;i++){int op=next(9);ops[op]++;long a=V[next(7)],b=V[next(7)];
                    int o=round%5==0&&next(2)==0?-1:4,f=round%5==0&&next(2)==0?2:4;req[i]=new Req(op,a,b,o,f);}
                var futures=new java.util.ArrayList<Future<?>>();
                for(int t=0;t<3;t++){int lane=t;futures.add(pool.submit(()->{
                    for(int i=0;i<2;i++){int index=lane*2+i;gate.await(5,TimeUnit.SECONDS);
                        int begin=clock.getAndIncrement();if(force)gate.await(5,TimeUnit.SECONDS);Receipt result=actual(cell,req[index]);int end=clock.getAndIncrement();
                        h[index]=new Event(req[index],begin,end,result);
                    }return null;
                }));}
                for(var f:futures)f.get(10,TimeUnit.SECONDS);
                long end=cell.load();require(valid(h,initial,end),"round="+round+" history="+java.util.Arrays.toString(h)+" end="+end);
                for(int i=0;i<6;i++){statuses[h[i].receipt().status()]++;for(int j=i+1;j<6;j++)if(h[i].begin()<h[j].end()&&h[j].begin()<h[i].end()){overlaps++;if(force)forcedPairs++;else naturalPairs++;}}
            }
        }finally{pool.shutdownNow();require(pool.awaitTermination(5,TimeUnit.SECONDS),"termination");}
        for(int n:ops)require(n>0,"op coverage");for(int n:statuses)require(n>0,"receipt coverage");
        require(forcedPairs>=504&&overlaps==forcedPairs+naturalPairs,"overlap census");
        System.out.println("JAVA_HISTORY_PASS histories=420 operations=2520 overlaps="+overlaps+" forced_pairs="+forcedPairs+" natural_pairs="+naturalPairs);
    }
}

import dev.atto.runtime.memory.PhysicalReservationLedgerV1;
import dev.atto.runtime.memory.PhysicalReservationLedgerV1.Receipt;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.*;
import java.math.BigInteger;

public final class LedgerU64ConcurrentOracle {
    static final int W=3, PHASES=8, N=W*PHASES;
    static final int RES=0, REF=1, READ=2;
    record Event(int kind,int token,long size,long start,long end,boolean ok,long value) {}
    record Key(int done,int live) {}
    static BigInteger unsigned(long x){return new BigInteger(Long.toUnsignedString(x));}
    static void require(boolean b){if(!b)throw new AssertionError("oracle failure");}
    static boolean linearizable(Event[] e,long cap){
        int[] pred=new int[N];long[] charge=new long[N];
        for(int i=0;i<N;i++){
            if(e[i].kind==RES)charge[i]=e[i].size;
            for(int j=0;j<N;j++)if(e[j].end<e[i].start)pred[i]|=1<<j;
        }
        return search(e,cap,pred,charge,0,0,new HashSet<>());
    }
    static boolean search(Event[] e,long cap,int[] pred,long[] charge,int done,int live,Set<Key> failed){
        if(done==(1<<N)-1)return live==0;
        var key=new Key(done,live);if(failed.contains(key))return false;
        BigInteger used=BigInteger.ZERO;for(int i=0;i<N;i++)if((live&(1<<i))!=0)used=used.add(unsigned(charge[i]));
        for(int i=0;i<N;i++)if((done&(1<<i))==0&&(pred[i]&~done)==0){
            Event a=e[i];int next=live;boolean ok;
            if(a.kind==RES){ok=Integer.bitCount(live)<2 && used.add(unsigned(a.size)).compareTo(unsigned(cap))<=0;if(ok)next|=1<<i;}
            else if(a.kind==REF){ok=a.token>=0&&(live&(1<<a.token))!=0;if(ok)next&=~(1<<a.token);}
            else {ok=true;if(!unsigned(a.value).equals(used))continue;}
            if(ok!=a.ok)continue;
            if(search(e,cap,pred,charge,done|(1<<i),next,failed))return true;
        }
        failed.add(key);return false;
    }
    public static void main(String[] args)throws Exception{
        int rounds=1800;long overlaps=0,competing=0,success=0,denied=0,reads=0,refunds=0,mutants=0;
        try(var pool=Executors.newFixedThreadPool(W)){
            for(int round=0;round<rounds;round++){
                int profile=round%6;
                long cap=new long[]{Long.MAX_VALUE,Long.MIN_VALUE,-1L,-2L,7L,1L}[profile];
                long[] sizes=switch(profile){
                    case 0 -> new long[]{Long.MAX_VALUE,Long.MIN_VALUE,1};
                    case 1,2 -> new long[]{Long.MIN_VALUE,Long.MAX_VALUE,1};
                    case 3 -> new long[]{Long.MIN_VALUE,Long.MAX_VALUE,Long.MAX_VALUE-1};
                    case 4 -> new long[]{3,4,5};
                    default -> new long[]{1,Long.MIN_VALUE,-1L};
                };
                var ledger=new PhysicalReservationLedgerV1(cap,2);
                var peer=new PhysicalReservationLedgerV1(1,1);var outsider=peer.reserve(1);
                var receipts=new Receipt[N];var events=new Event[N];var clock=new AtomicLong();var barrier=new CyclicBarrier(W);
                var tasks=new ArrayList<Future<?>>();
                for(int w=0;w<W;w++){
                    final int worker=w;
                    tasks.add(pool.submit(()->{
                        for(int p=0;p<PHASES;p++){
                            barrier.await(10,TimeUnit.SECONDS);
                            int id=p*W+worker;int kind=(p==0||p==4)?RES:(p==1||p==6)?READ:REF;
                            long size=sizes[worker];int token=-1;Receipt r=null;
                            if(kind==REF){
                                if(p==2){for(int j=0;j<W;j++)if(receipts[j]!=null){token=j;r=receipts[j];break;}}
                                else if(p==3){token=worker;r=receipts[token];}
                                else if(p==5){if(worker==0)r=outsider;else{token=worker;r=receipts[token];}}
                                else if(p==7){token=4*W+worker;r=receipts[token];}
                                if(r==null)token=-1;
                            }
                            long start=clock.incrementAndGet();boolean ok;long value=0;
                            if(kind==RES){r=ledger.reserve(size);receipts[id]=r;ok=r!=null;}
                            else if(kind==REF)ok=ledger.acknowledgeReclaim(r);
                            else{value=ledger.used();ok=true;}
                            long end=clock.incrementAndGet();events[id]=new Event(kind,token,size,start,end,ok,value);
                        }
                        return null;
                    }));
                }
                for(var f:tasks)f.get(15,TimeUnit.SECONDS);
                require(ledger.used()==0&&peer.used()==1&&peer.acknowledgeReclaim(outsider));
                require(linearizable(events,cap));
                for(int i=0;i<N;i++){
                    Event a=events[i];if(a.kind==READ)reads++;else if(a.ok){if(a.kind==RES)success++;else refunds++;}else denied++;
                    for(int j=0;j<i;j++)if(a.start<events[j].end&&events[j].start<a.end)overlaps++;
                }
                long won=Arrays.stream(events,2*W,3*W).filter(Event::ok).count();require(won==1);competing++;
                // Negative control: impossible read is not accepted by the independent checker.
                Event[] bad=events.clone();Event r=bad[W];bad[W]=new Event(READ,-1,0,r.start,r.end,true,r.value^1L);
                require(!linearizable(bad,cap));mutants++;
            }
        }
        System.out.printf("U64_CONCURRENT_LEDGER_PASS histories=%d events=%d overlaps=%d competing_refund_histories=%d reserve=%d refund=%d denied=%d reads=%d impossible_read_mutants=%d%n",rounds,rounds*N,overlaps,competing,success,refunds,denied,reads,mutants);
    }
}

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.CountDownLatch;

/** Host reference: checked guards over explicitly closed shared foreign memory. */
public final class ArenaMultiPinFfmV1 {
    private static final int CAP=4, CYCLES=120;
    private static final long END=-1L;
    private static void check(boolean ok){if(!ok)throw new AssertionError("pin invariant");}
    private static final class Table {
        private Arena arena;
        private MemorySegment segment;
        private long epoch,next;
        private boolean closing,sealed;
        private int count;
        private final boolean[] live=new boolean[CAP];
        private final long[] serial=new long[CAP];
        synchronized boolean reopen(){if(arena!=null||sealed||epoch==END)return false;
            Arena fresh=Arena.ofShared();
            try {MemorySegment mem=fresh.allocate(ValueLayout.JAVA_LONG);mem.set(ValueLayout.JAVA_LONG,0,42L);arena=fresh;segment=mem;}
            catch(RuntimeException|Error e){fresh.close();throw e;}
            epoch++;next=0;closing=false;return true;}
        synchronized Pin acquire(){if(arena==null||closing||next==END)return null;
            for(int i=0;i<CAP;i++)if(!live[i]){Pin pin=new Pin(this,epoch,next,i);serial[i]=next++;live[i]=true;count++;audit();return pin;}return null;}
        private boolean exact(Pin p){return p.table==this&&arena!=null&&p.epoch==epoch&&live[p.index]&&serial[p.index]==p.serial;}
        synchronized long read(Pin p){if(!exact(p))throw new IllegalStateException("stale pin");return segment.get(ValueLayout.JAVA_LONG,0);}
        synchronized boolean release(Pin p){if(!exact(p))return false;live[p.index]=false;count--;audit();return true;}
        synchronized void closeAdmission(){if(arena!=null)closing=true;}
        synchronized boolean retire(){if(arena==null||!closing||count!=0)return false;arena.close();arena=null;segment=null;sealed=epoch==END;audit();return true;}
        private void audit(){int n=0;for(boolean x:live)if(x)n++;check(n==count);check(arena!=null||count==0);}
    }
    private static final class Pin implements AutoCloseable {
        private final Table table; private final long epoch,serial; private final int index;
        Pin(Table t,long e,long s,int i){table=t;epoch=e;serial=s;index=i;}
        long read(){return table.read(this);}
        @Override public void close(){table.release(this);}
    }
    private static void stale(Pin p){try{p.read();throw new AssertionError("stale pin accepted");}catch(IllegalStateException expected){/* exact rejection */}}
    private static void closedSegment(MemorySegment s){try{s.get(ValueLayout.JAVA_LONG,0);throw new AssertionError("closed segment accepted");}catch(IllegalStateException expected){/* FFM scope closed */}}
    private static int[] order(int n){int[] left={0,1,2,3},out=new int[CAP];for(int i=0;i<CAP;i++){int k=n%(CAP-i);n/=CAP-i;out[i]=left[k];for(int j=k;j+1<CAP-i;j++)left[j]=left[j+1];}return out;}
    private static void await(CountDownLatch l){try{l.await();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}}
    private static Thread worker(Runnable r){Thread t=new Thread(r);t.setUncaughtExceptionHandler((th,e)->{e.printStackTrace();System.exit(1);});return t;}
    private static final class Expected extends RuntimeException {private static final long serialVersionUID=1L;}
    public static void main(String[] args)throws InterruptedException{
        Table table=new Table();Pin[] old=null;int staleCount=0,retireDenials=0,duplicates=0,exceptionReleases=0;
        for(int c=0;c<CYCLES;c++){
            check(table.reopen());MemorySegment raw=table.segment;Pin[] pins=new Pin[CAP];for(int i=0;i<CAP;i++)pins[i]=table.acquire();check(table.acquire()==null);
            if(old!=null)for(Pin p:old){stale(p);check(!table.release(p));staleCount+=2;}
            Pin prior=pins[0];prior.close();pins[0]=table.acquire();check(prior.index==pins[0].index&&prior.serial!=pins[0].serial);stale(prior);check(!table.release(prior));staleCount+=2;
            CountDownLatch ready=new CountDownLatch(CAP);CountDownLatch[] go=new CountDownLatch[CAP],done=new CountDownLatch[CAP];Thread[] th=new Thread[CAP];
            for(int i=0;i<CAP;i++){final int k=i;go[i]=new CountDownLatch(1);done[i]=new CountDownLatch(1);th[i]=worker(()->{try(Pin pin=pins[k]){check(pin.read()==42);ready.countDown();await(go[k]);check(pin.read()==42);if(k==0)throw new Expected();}catch(Expected expected){check(k==0);}finally{done[k].countDown();}});th[i].start();}
            ready.await();table.closeAdmission();check(table.acquire()==null);
            for(int i:order(c%24)){check(!table.retire());retireDenials++;go[i].countDown();done[i].await();check(!table.release(pins[i]));duplicates++;}
            for(Thread t:th)t.join();exceptionReleases++;check(table.retire());closedSegment(raw);old=pins;
        }
        // Quiescent boundary setup: next epoch and serial reach their actual unsigned limit.
        table.epoch=END-1;check(table.reopen());table.next=END-1;Pin last=table.acquire();check(last!=null&&last.serial==END-1&&table.acquire()==null);table.closeAdmission();check(!table.retire());last.close();check(table.retire()&&!table.reopen());
        System.out.printf("cycles=%d readers=%d permutations=24 stale=%d duplicate=%d retirement_denials=%d exception_releases=%d closed_segments=%d terminal=1%n",CYCLES,CYCLES*CAP,staleCount,duplicates,retireDenials,exceptionReleases,CYCLES);
    }
}

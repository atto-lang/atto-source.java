// HOST_ONLY: logical mailbox receipt ledger; no guest transport or GC guarantee.
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MailboxReceiptV2 {
    private enum Phase { EMPTY, OWNED, ESCROW, RETIRING }
    private record Receipt(Object issuer, long gen, int owner, Phase kind) {}
    private static final class Ledger {
        private final Object issuer = new Object();
        private long gen;
        private int owner;
        private Phase phase = Phase.EMPTY;
        private final int[] charge = new int[2];
        private final boolean[] open = {true,true};
        private int mailbox;
        private Receipt receipt() { return new Receipt(issuer,gen,owner,phase); }
        private boolean valid(Receipt r, Phase expected) {
            return r != null && r.issuer()==issuer && r.gen()==gen && r.owner()==owner
                && r.kind()==expected && phase==expected;
        }
        private void check() {
            require(charge[0]+charge[1]==(phase==Phase.EMPTY?0:32));
            require(charge[owner]==(phase==Phase.EMPTY?0:32));
            require(mailbox==(phase==Phase.ESCROW?1:0));
            require(phase!=Phase.OWNED||open[owner]);
            require(phase!=Phase.ESCROW||(open[0]&&open[1]));
        }
        synchronized Receipt allocate(int a) {
            if(phase!=Phase.EMPTY||!open[a]||gen==-1L)return null;
            gen++;owner=a;phase=Phase.OWNED;charge[a]=32;check();return receipt();
        }
        synchronized Receipt send(int caller,Receipt r) {
            if(!valid(r,Phase.OWNED)||caller!=owner||!open[1-owner]||gen==-1L)return null;
            gen++;phase=Phase.ESCROW;mailbox=1;check();return receipt();
        }
        synchronized Receipt settle(int caller,Receipt r,boolean receive) {
            if(!valid(r,Phase.ESCROW)||caller!=(receive?1-owner:owner))return null;
            if(receive){charge[owner]=0;owner=1-owner;charge[owner]=32;}
            phase=Phase.OWNED;mailbox=0;check();return receipt();
        }
        synchronized Receipt stop(int a) {
            open[a]=false;
            if(phase==Phase.ESCROW){mailbox=0;phase=open[owner]?Phase.OWNED:Phase.RETIRING;}
            else if(phase==Phase.OWNED&&a==owner)phase=Phase.RETIRING;
            check();return receipt();
        }
        synchronized boolean release(int caller,Receipt r) {
            if(caller!=owner||!(valid(r,Phase.OWNED)||valid(r,Phase.RETIRING)))return false;
            charge[owner]=0;phase=Phase.EMPTY;check();return true;
        }
    }
    private static void require(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args) throws Exception {
        ExecutorService pool=Executors.newFixedThreadPool(2);
        int receives=0,cancels=0;
        try {
            for(int i=0;i<2048;i++){
                Ledger l=new Ledger(),foreign=new Ledger();int a=i%2;
                Receipt first=l.allocate(a),other=foreign.allocate(a);
                require(l.send(a,other)==null);require(foreign.release(a,other));
                Receipt ticket=l.send(a,first);require(ticket!=null);
                require(!l.release(a,first));require(!l.release(a,ticket));
                CountDownLatch gate=new CountDownLatch(1);
                Future<Receipt> receive=pool.submit(()->{gate.await();return l.settle(1-a,ticket,true);});
                Future<Receipt> cancel=pool.submit(()->{gate.await();return l.settle(a,ticket,false);});
                gate.countDown();Receipt r=receive.get(),c=cancel.get();require((r==null)!=(c==null));
                if(r!=null)receives++;else cancels++;
                Receipt winner=r!=null?r:c;int owner=winner.owner();
                require(l.settle(a,ticket,false)==null);require(l.settle(1-a,ticket,true)==null);
                require(!l.release(owner,ticket));require(!l.release(owner,first));
                Receipt retiring=l.stop(owner);require(!l.release(owner,winner));
                require(l.release(owner,retiring));require(!l.release(owner,retiring));
            }
            Ledger l=new Ledger();l.gen=-2L;Receipt end=l.allocate(0);
            require(end!=null&&end.gen()==-1L);require(l.send(0,end)==null);
            require(l.release(0,end));require(l.allocate(0)==null);
        } finally {pool.shutdownNow();}
        require(receives+cancels==2048);
        System.out.println("PASS races=2048 receive="+receives+" cancel="+cancels+" live=0");
    }
}

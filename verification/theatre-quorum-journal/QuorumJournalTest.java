import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
public final class QuorumJournalTest {
    static void check(boolean x){if(!x)throw new AssertionError();}
    static QuorumJournalReference.Command cmd(QuorumJournalReference.Kind k,long o,long e,long g,long s,long d){return new QuorumJournalReference.Command(k,o,e,g,s,d);}
    public static void main(String[] args)throws InterruptedException{
        var C=QuorumJournalReference.Kind.COMMIT;var S=QuorumJournalReference.Kind.SEAL;var T=QuorumJournalReference.Kind.TRANSFER;var P=QuorumJournalReference.Kind.PUBLISH;
        var OK=QuorumJournalReference.Status.OK;var N=QuorumJournalReference.Status.NO_QUORUM;var ST=QuorumJournalReference.Status.STALE;
        int commits=0,denials=0,transfers=0,races=0,retries=0;
        for(int w:new int[]{1,2,7,32})for(int round=0;round<32;round++){
            var q=new QuorumJournalReference(1,w);long o=1,e=0,g=1,v=0;
            for(int s=1;s<=64;s++){
                long d=(s%3)-1;var c=cmd(C,o,e,g,s,d);
                for(int mask:new int[]{0,1,2,4}){q.setReachable(mask);var before=q.snapshot();check(q.submit(c).status()==N);check(q.snapshot().equals(before));denials++;}
                q.setReachable(new int[]{3,5,6,7}[s%4]);check(q.submit(c).status()==OK);v+=d;commits++;
                check(q.submit(c).status()==QuorumJournalReference.Status.RETRY);retries++;
                check(q.snapshot().value()==v&&q.snapshot().rows()<=w);
                if(s>w){var before=q.snapshot();check(q.submit(cmd(C,o,e,g,s-w,0)).status()==QuorumJournalReference.Status.EXPIRED);check(q.snapshot().equals(before));denials++;}
                if(s%8==0){check(q.submit(cmd(S,o,e,g,0,0)).status()==OK);long old=o;check(q.submit(cmd(T,o,e,g,0,3-o)).status()==OK);o=3-o;e++;g++;transfers++;
                    check(q.submit(cmd(C,old,e-1,g-1,s+1,100)).status()==ST);denials++;
                    check(q.submit(cmd(C,o,e,g,s+1,100)).status()==QuorumJournalReference.Status.PHASE);denials++;
                    check(q.submit(cmd(P,o,e,g,0,0)).status()==OK);}
            }
        }
        for(int i=0;i<128;i++){
            var q=new QuorumJournalReference(1,4);var start=new CountDownLatch(1);var r=new AtomicReference<QuorumJournalReference.Receipt>();
            Thread a=new Thread(()->{try{start.await();r.set(q.submit(cmd(C,1,0,1,1,5)));}catch(InterruptedException x){throw new AssertionError(x);}});
            Thread b=new Thread(()->{try{start.await();q.setReachable(1);}catch(InterruptedException x){throw new AssertionError(x);}});
            a.start();b.start();start.countDown();a.join();b.join();var got=r.get();check(got!=null);check(got.status()==OK&&q.snapshot().value()==5||got.status()==N&&q.snapshot().value()==0);check(q.submit(cmd(C,1,0,1,2,5)).status()==N);races++;
        }
        var x=new QuorumJournalReference(1,1);check(x.submit(cmd(C,1,0,1,1,Long.MAX_VALUE)).status()==OK);var before=x.snapshot();check(x.submit(cmd(C,1,0,1,2,1)).status()==QuorumJournalReference.Status.EXHAUSTED);check(x.snapshot().equals(before));
        System.out.printf("commits=%d denials=%d transfers=%d retries=%d races=%d overflow=1%n",commits,denials,transfers,retries,races);
    }
}

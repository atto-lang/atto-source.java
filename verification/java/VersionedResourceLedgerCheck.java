package dev.oreslang.runtime;

public final class VersionedResourceLedgerCheck {
    private static void check(boolean b){if(!b)throw new AssertionError("ledger invariant");}
    private static void usage(VersionedResourceLedger l,long s,long b){check(l.usage().equals(new VersionedResourceLedger.Usage(s,b)));}
    private static VersionedResourceLedger.Change c(VersionedResourceLedger.Receipt r,long e,long n,long v){return new VersionedResourceLedger.Change(r,e,n,v);}
    private static boolean apply(VersionedResourceLedger l,VersionedResourceLedger.Owner o,VersionedResourceLedger.Change... c){return l.replace(o,c);}
    public static void main(String[] args)throws InterruptedException{
        for(int i=0;i<256;i++){
            var l=new VersionedResourceLedger(2,2,4,4);var a=VersionedResourceLedger.owner();var b=VersionedResourceLedger.owner();
            var x=l.reserve(a,1,1,1);var y=l.reserve(a,2,1,1);
            var foreign=new VersionedResourceLedger(2,2,4,4);var z=foreign.reserve(a,1,1,1);
            check(!apply(l,a,c(x,0,1,0),c(z,0,1,0)));check(!apply(l,b,c(x,0,1,0)));usage(l,2,0);
            check(apply(l,a,c(x,0,2,0)));check(apply(l,a,c(x,2,0,1)));usage(l,2,0);
            check(!apply(l,a,c(x,0,1,0)));check(!apply(l,a,c(x,0,2,2),c(y,0,1,1)));usage(l,2,0);
            boolean[] ok=new boolean[2];Thread t=new Thread(()->ok[0]=apply(l,a,c(x,0,0,2)));Thread u=new Thread(()->ok[1]=apply(l,a,c(x,0,0,2)));t.start();u.start();t.join();u.join();check(ok[0]!=ok[1]);usage(l,2,0);
            check(apply(l,a,c(x,0,1,3)));check(!apply(l,a,c(x,1,0,4),c(y,0,1,0)));usage(l,2,1);
            check(!apply(l,a,c(y,0,1,0),c(y,0,2,0)));check(!apply(l,a,c(y,0,4,0)));usage(l,2,1);
            check(l.release(a,x));usage(l,1,0);var r=l.reserve(a,1,1,1);check(!l.release(a,x));check(!apply(l,a,c(x,0,1,0)));usage(l,2,0);
            check(apply(l,a,c(y,0,2,0),c(r,0,2,0)));usage(l,2,4);check(l.release(a,y)&&l.release(a,r));usage(l,0,0);
        }
        System.out.println("JAVA_VERSION_PASS cycles=256 same_value_races=256 aba=256 mixed=256 exhaustion=256 foreign=512 duplicate=256 capacity=256 stale_retired=512");
    }
}

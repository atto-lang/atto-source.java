import java.math.BigInteger;

// HOST_ONLY: offset arithmetic, not a physical allocator or compiled Atto guest.
public final class ActorBumpU64Reference {
    static final BigInteger ZERO=BigInteger.ZERO;
    static final BigInteger TWO64=BigInteger.ONE.shiftLeft(64);
    static int compare(long a,long b){return Long.compareUnsigned(a,b);}
    record Admission(long start,long end) {}
    static Admission reserve(long cap,long cur,long size,long align){
        if(compare(cur,cap)>0 || size==0 || align==0 || (align&(align-1))!=0)return null;
        long padding=(-cur)&(align-1);
        long remaining=cap-cur;
        if(compare(padding,remaining)>0 || compare(size,remaining-padding)>0)return null;
        long start=cur+padding;
        return new Admission(start,start+size);
    }
    static BigInteger unsigned(long x){return x>=0?BigInteger.valueOf(x):BigInteger.valueOf(x).add(TWO64);}
    static long seed=0xd783297abc912efaL;
    static long next(){seed^=seed<<13;seed^=seed>>>7;seed^=seed<<17;return seed;}
    static int cases,accepted;
    static void check(long cap,long cur,long size,long a){
        Admission actual=reserve(cap,cur,size,a);
        BigInteger c=unsigned(cap),u=unsigned(cur),n=unsigned(size),alignment=unsigned(a);
        Admission expected=null;
        if(u.compareTo(c)<=0 && n.signum()>0 && alignment.signum()>0 && alignment.bitCount()==1){
            BigInteger start=u.add(alignment).subtract(BigInteger.ONE).divide(alignment).multiply(alignment);
            BigInteger end=start.add(n);
            if(end.compareTo(c)<=0)expected=new Admission(start.longValue(),end.longValue());
        }
        if(!java.util.Objects.equals(actual,expected))throw new AssertionError("oracle mismatch");
        cases++;if(actual!=null)accepted++;
    }
    public static void main(String[] args){
        long[] v={0,1,2,3,7,8,15,16,31,32,63,64,0xffffffffL,1L<<32,Long.MIN_VALUE,-2L,-1L};
        for(long cap:v)for(long cur:v)for(long size:v)for(long a:v)check(cap,cur,size,a);
        for(int i=0;i<1000000;i++){
            long cap=next(),cur=next(),size=next(),a=1L<<(next()&63);
            if(i%2==0)cur=cap==0?0:Long.remainderUnsigned(cur,cap);
            if(i%3==0)size&=0xffffL;
            check(cap,cur,size,a);
        }
        System.out.printf("PASS cases=%d accepted=%d denied=%d%n",cases,accepted,cases-accepted);
    }
}

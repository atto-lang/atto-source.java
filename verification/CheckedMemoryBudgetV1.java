// HOST_ONLY: unsigned 64-bit accounting reference, not Atto compiler execution.
import java.math.BigInteger;
public final class CheckedMemoryBudgetV1 {
    static boolean le(long a,long b){return Long.compareUnsigned(a,b)<=0;}
    static boolean reserve(long[] x,long cap,long n){
        if(!le(x[0],cap)||!le(n,cap-x[0]))return false;
        x[0]+=n;return true;
    }
    static boolean transfer(long[] x,long[] y,long cap,long n){
        if(x==y||!le(n,x[0])||!le(y[0],cap)||!le(n,cap-y[0]))return false;
        x[0]-=n;y[0]+=n;return true;
    }
    static BigInteger wide(long x){return new BigInteger(Long.toUnsignedString(x));}
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args){
        long count=0;
        for(long a=0;a<64;a++)for(long c=0;c<64;c++)for(long n=0;n<64;n++){
            long[] x={a};boolean ok=reserve(x,c,n);
            check(ok==(a+n<=c));check(x[0]==(ok?a+n:a));count++;
        }
        long[] v={0,1,2,4294967294L,4294967295L,4294967296L,Long.MAX_VALUE,-2,-1};
        for(long a:v)for(long b:v)for(long c:v){
            long[] x={a};boolean ok=reserve(x,b,c);
            check(ok==(wide(a).add(wide(c)).compareTo(wide(b))<=0));
            check(x[0]==(ok?a+c:a));count++;
            for(long n:v){long[] from={a},to={b};ok=transfer(from,to,c,n);
                check(ok==(le(n,a)&&wide(b).add(wide(n)).compareTo(wide(c))<=0));
                check(from[0]==(ok?a-n:a)&&to[0]==(ok?b+n:b));
                check(wide(from[0]).add(wide(to[0])).equals(wide(a).add(wide(b))));count++;
            }
        }
        long[] x={0};for(int i=0;i<1000000;i++){check(reserve(x,64,64));check(x[0]==64);x[0]-=64;}check(x[0]==0);
        check(!transfer(x,x,64,0));
        System.out.println("PASS cases="+count+" churn=1000000");
    }
}

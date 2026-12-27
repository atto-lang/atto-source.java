// Host only: actual runtime atomic vs independent BigInteger oracle.
import dev.oreslang.runtime.AtomicI64Cell;
import java.math.BigInteger;

public final class AtomicI64WideOracle {
    private static final long[] VALUES = {Long.MIN_VALUE,Long.MIN_VALUE+1,Long.MIN_VALUE/2,-2,-1,0,1,2,Long.MAX_VALUE/2,Long.MAX_VALUE-1,Long.MAX_VALUE};
    private static final BigInteger MIN=BigInteger.valueOf(Long.MIN_VALUE), MAX=BigInteger.valueOf(Long.MAX_VALUE);
    private static void require(boolean ok,String reason) {if(!ok) throw new AssertionError(reason);}
    public static void main(String[] args) {
        int cases=0;
        for(long a:VALUES) for(long b:VALUES) for(int order=-1;order<=5;order++) for(boolean sub:new boolean[]{false,true}) {
            var c=new AtomicI64Cell(a);
            BigInteger wide=sub?BigInteger.valueOf(a).subtract(BigInteger.valueOf(b)):BigInteger.valueOf(a).add(BigInteger.valueOf(b));
            boolean invalid=order<0||order>4,overflow=wide.compareTo(MIN)<0||wide.compareTo(MAX)>0;
            String actual;
            long observed=0;
            try {observed=sub?c.fetch_sub(b,order):c.fetch_add(b,order);actual="ok";}
            catch(IllegalArgumentException e){actual="invalid";}
            catch(ArithmeticException e){actual="overflow";}
            String expected=invalid?"invalid":overflow?"overflow":"ok";
            String context=" a="+a+" b="+b+" order="+order+" sub="+sub;
            require(actual.equals(expected),"receipt"+context);
            if(expected.equals("ok")) require(observed==a,"observed"+context);
            require(c.load()==(expected.equals("ok")?wide.longValueExact():a),"state"+context);
            cases++;
        }
        var c=new AtomicI64Cell(6);
        require(c.fetch_and(3,4)==6,"and");require(c.fetch_or(4,4)==2,"or");
        require(c.fetch_xor(3,4)==6,"xor");require(c.swap(42,4)==5,"swap");
        var fail=c.compare_exchange(41,7,4,4);
        require(!fail.exchanged()&&fail.observed()==42&&c.load()==42,"CAS fail");
        var pass=c.compare_exchange(42,7,4,4);
        require(pass.exchanged()&&pass.observed()==42&&c.load()==7,"CAS pass");
        c.store(9,4);require(c.load(4)==9,"store/load");
        require(cases==1694,"case census");
        System.out.println("JAVA_ATOMIC_WIDE_ORACLE_PASS cases="+cases);
    }
}

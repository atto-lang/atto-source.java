// Standalone reference, not compiler/runtime implementation.
import java.math.BigInteger;
public final class RequestCounterBoundary {
 static Long increment(long x,long cap){return Long.compareUnsigned(x,cap)<0?Long.valueOf(x+1):null;}
 record Release(long released,long outstanding){}
 static Release release(long i,long r){return Long.compareUnsigned(r,i)<0?new Release(r+1,i-r-1):null;}
 static BigInteger unsigned(long x){return new BigInteger(Long.toUnsignedString(x));}
 static void require(boolean x){if(!x)throw new IllegalStateException("counter invariant");}
 public static void main(String[] args){
  long[] b={0,1,2,(1L<<32)-1,1L<<32,(1L<<53)-1,1L<<53,(1L<<53)+1,Long.MAX_VALUE,Long.MIN_VALUE,-3,-2,-1};
  int count=0;
  for(long x:b)for(long cap:b){
   Long n=increment(x,cap);Release r=release(cap,x);
   BigInteger bx=unsigned(x),bc=unsigned(cap);
   if(bx.compareTo(bc)<0){require(n!=null&&unsigned(n).equals(bx.add(BigInteger.ONE)));require(r!=null&&unsigned(r.released()).equals(bx.add(BigInteger.ONE))&&unsigned(r.outstanding()).equals(bc.subtract(bx).subtract(BigInteger.ONE)));}
   else require(n==null&&r==null);
   count++;
  }
  require(-1L+1L==0L);require(increment(-1,-1)==null);require(release(-1,-2).equals(new Release(-1,0)));
  System.out.println("COUNTER_NATIVE_PASS issues="+count+" releases="+count+" controls=3 HOST_REFERENCE_ONLY");
 }
}

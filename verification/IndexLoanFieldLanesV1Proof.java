import dev.atto.compiler.lifetime.IndexLoanLayoutV1;
import java.util.HashSet;

public final class IndexLoanFieldLanesV1Proof {
    private static void require(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args){
        long cases=0,separated=0;
        for(long n=1;n<=4;n++)for(long s=1;s<=5;s++)for(long o=0;o<s;o++)for(long w=1;w<=s-o;w++){
            var a=IndexLoanLayoutV1.create(3,n,s,o,w).orElseThrow();
            for(long p=0;p<s;p++)for(long q=1;q<=s-p;q++)
            for(long lo=0;lo<n;lo++)for(long hi=lo+1;hi<=n;hi++)
            for(long l=0;l<n;l++)for(long h=l+1;h<=n;h++){
                var bytes=new HashSet<Long>();
                for(long i=lo;i<hi;i++)for(long x=0;x<w;x++)bytes.add(3+i*s+o+x);
                boolean overlap=false;
                for(long j=l;j<h;j++)for(long x=0;x<q;x++)overlap|=bytes.contains(3+j*s+p+x);
                boolean actual=a.fieldRangesDisjoint(lo,hi,p,q,l,h).orElseThrow();
                require(actual==!overlap);cases++;if(actual)separated++;
            }
        }
        var a=IndexLoanLayoutV1.create(0,2,4,0,2).orElseThrow();
        for(long[] pair:new long[][]{{0,0},{4,1},{Long.MAX_VALUE,2},{-1,1},{0,-1}})
            require(a.fieldRangesDisjoint(0,1,pair[0],pair[1],1,2).isEmpty());
        require(a.fieldRangesDisjoint(0,1,2,2,1,1).isEmpty());
        require(a.fieldRangesDisjoint(-1,1,2,2,1,2).isEmpty());
        require(a.fieldRangesDisjoint(0,3,2,2,1,2).isEmpty());
        require(a.fieldRangesDisjoint(0,2,2,2,0,2).orElseThrow());
        require(!a.fieldRangesDisjoint(0,2,1,2,0,2).orElseThrow());
        var end=IndexLoanLayoutV1.create((1L<<32)-4,1,4,0,2).orElseThrow();
        require(end.fieldRangesDisjoint(0,1,2,2,0,1).orElseThrow());
        require(cases==54166&&separated==27230);
        System.out.printf("cases=%d separated=%d%n",cases,separated);
    }
}

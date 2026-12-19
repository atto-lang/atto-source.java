import dev.atto.compiler.lifetime.IndexLoanLayoutV1;
import dev.atto.compiler.lifetime.IndexLoanLayoutV1.Bytes;

public final class IndexLoanLayoutV1Proof {
    private static void require(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args){
        long layouts=0,cases=0,separated=0,bytePairs=0;
        for(long n=1;n<=5;n++)for(long s=1;s<=5;s++)for(long o=0;o<s;o++)for(long w=1;w<=s-o;w++){
            var a=IndexLoanLayoutV1.create(3,n,s,o,w).orElseThrow();layouts++;
            for(long lo=0;lo<n;lo++)for(long hi=lo+1;hi<=n;hi++)
            for(long l=0;l<n;l++)for(long h=l+1;h<=n;h++){
                boolean overlap=false;
                for(long i=lo;i<hi;i++)for(long j=l;j<h;j++){
                    long x=3+i*s+o,y=3+j*s+o;
                    require(a.fieldBytes(i).orElseThrow().equals(new Bytes(x,x+w)));
                    require(a.fieldBytes(j).orElseThrow().equals(new Bytes(y,y+w)));
                    for(long p=x;p<x+w;p++)for(long q=y;q<y+w;q++){bytePairs++;overlap|=p==q;}
                }
                boolean d=a.rangesDisjoint(lo,hi,l,h).orElseThrow();
                require(d==!overlap);cases++;if(d)separated++;
            }
        }
        long cap=1L<<32,max=Long.MAX_VALUE;
        for(long[] v:new long[][]{{0,0,1,0,1},{0,1,0,0,1},{0,1,1,0,0},{0,1,1,1,1},
            {0,1,1,max,2},{0,max,2,0,1},{max,1,1,0,1},{cap-1,1,2,0,1},
            {cap,1,1,0,1},{0,1,2,0,3},{-1,1,1,0,1},{0,-1,1,0,1},{0,1,1,-1,1}})
            require(IndexLoanLayoutV1.create(v[0],v[1],v[2],v[3],v[4]).isEmpty());
        var a=IndexLoanLayoutV1.create(cap-6,2,3,1,2).orElseThrow();
        require(a.fieldBytes(1).orElseThrow().equals(new Bytes(cap-2,cap)));
        require(a.fieldBytes(2).isEmpty()&&a.fieldBytes(-1).isEmpty());
        for(long[] r:new long[][]{{0,0},{2,1},{0,3},{max,max},{-1,1}}){
            require(a.rangesDisjoint(0,1,r[0],r[1]).isEmpty());
            require(a.rangesDisjoint(r[0],r[1],0,1).isEmpty());
        }
        require(a.rangesDisjoint(0,1,1,2).orElseThrow());
        require(!a.rangesDisjoint(0,1,0,1).orElseThrow());
        var full=IndexLoanLayoutV1.create(0,cap,1,0,1).orElseThrow();
        require(full.fieldBytes(cap-1).orElseThrow().equals(new Bytes(cap-1,cap)));
        require(full.fieldBytes(cap).isEmpty());
        require(layouts==175&&cases==12985&&separated==3920&&bytePairs==317044);
        System.out.printf("layouts=%d cases=%d separated=%d bytePairs=%d%n",layouts,cases,separated,bytePairs);
    }
}

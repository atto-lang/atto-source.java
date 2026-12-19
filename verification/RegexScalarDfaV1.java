// Candidate scalar-full-v1 kernel; host verification only, not guest admission.
import java.util.ArrayList;
import java.util.List;

public final class RegexScalarDfaV1 {
    enum Outcome { MATCH, NO_MATCH, BUDGET, INVALID_INPUT }
    record Result(Outcome kind, long used) {}
    private final int[] bounds, rows;
    private final boolean[] accept;
    private final int start;
    private static boolean scalar(int x) { return x>=0 && x<=0x10ffff && !(x>=0xd800 && x<=0xdfff); }
    RegexScalarDfaV1(int[] c, int[] r, boolean[] a, int s) {
        if(c==null || r==null || a==null || a.length<1 || a.length>4096 ||
           c.length<4 || c.length>8192 || c.length%2!=0 ||
           (long)a.length*(c.length/2)>1048576 || r.length!=a.length*(c.length/2) || s<0 || s>=a.length)
            throw new IllegalArgumentException("shape");
        bounds=c.clone(); rows=r.clone(); accept=a.clone(); start=s;
        int next=0;
        for(int i=0;i<bounds.length;i+=2) {
            int lo=bounds[i],hi=bounds[i+1];
            if(lo!=next || hi<lo || !scalar(lo) || !scalar(hi) || (lo<0xd800 && hi>=0xe000))
                throw new IllegalArgumentException("alphabet");
            next=hi==0xd7ff?0xe000:hi+1;
        }
        if(next!=0x110000) throw new IllegalArgumentException("alphabet end");
        for(int q:rows) if(q<0 || q>=accept.length) throw new IllegalArgumentException("target");
    }
    Result run(String input,long limit) {
        if(input==null) return new Result(Outcome.INVALID_INPUT,0);
        if(limit<0) return new Result(Outcome.BUDGET,0);
        int q=start,k=bounds.length/2; long used=0;
        for(int i=0;i<input.length();) {
            int cp=input.codePointAt(i);
            if(!scalar(cp)) return new Result(Outcome.INVALID_INPUT,used);
            if(used==limit) return new Result(Outcome.BUDGET,used);
            ++used; i+=Character.charCount(cp);
            int lo=0,hi=k;
            while(lo<hi) { int mid=lo+(hi-lo)/2; if(cp>bounds[2*mid+1]) lo=mid+1; else hi=mid; }
            q=rows[q*k+lo];
        }
        return new Result(accept[q]?Outcome.MATCH:Outcome.NO_MATCH,used);
    }
    static void require(boolean ok) { if(!ok) throw new AssertionError("verification failed"); }
    public static void main(String[] args) {
        int[] c={0,96,97,97,98,0xd7ff,0xe000,0x10ffff};
        List<String> words=new ArrayList<>(); words.add("");
        for(int n=0;n<3;n++) { int count=words.size(); for(int i=0;i<count;i++) {
            String w=words.get(i); if(w.codePointCount(0,w.length())==n) for(String ch:List.of("a","b","😀")) words.add(w+ch);
        }}
        int outcomes=0,budgets=0,rejected=0;
        for(int m=0;m<16;m++) for(int f=0;f<4;f++) {
            int[][] d={{m&1,(m>>1)&1},{(m>>2)&1,(m>>3)&1}};
            boolean[] a={(f&1)!=0,(f&2)!=0};
            int[] r={d[0][1],d[0][0],d[0][1],d[0][1],d[1][1],d[1][0],d[1][1],d[1][1]};
            var p=new RegexScalarDfaV1(c,r,a,0);
            for(String w:words) {
                int q=0; int[] cps=w.codePoints().toArray(); for(int cp:cps) q=d[q][cp=='a'?0:1];
                var got=p.run(w,cps.length); require(got.kind()==(a[q]?Outcome.MATCH:Outcome.NO_MATCH)&&got.used()==cps.length); outcomes++;
                for(int b=0;b<cps.length;b++) { var x=p.run(w,b); require(x.kind()==Outcome.BUDGET&&x.used()==b); budgets++; }
            }
        }
        int[] r={0,1,0,0,1,1,1,1}; boolean[] a={false,true};
        var p=new RegexScalarDfaV1(c,r,a,0); r[1]=0; a[1]=false;
        require(p.run("a",1).kind()==Outcome.MATCH);
        require(p.run("\ud800",1).kind()==Outcome.INVALID_INPUT);
        for(int i=0;i<8;i++) {
            int[] cc=c.clone(),rr=r.clone(); boolean[] aa=a.clone(); int s=0;
            switch(i) { case 0->cc[0]=1; case 1->cc[2]=96; case 2->cc[5]=0xe000; case 3->cc=java.util.Arrays.copyOf(cc,6); case 4->rr=java.util.Arrays.copyOf(rr,7); case 5->rr[0]=2; case 6->rr[0]=-1; case 7->s=2; }
            try { new RegexScalarDfaV1(cc,rr,aa,s); } catch(IllegalArgumentException e) { rejected++; continue; }
            throw new AssertionError("malformed program admitted");
        }
        System.out.println("outcomes="+outcomes+" budgets="+budgets+" rejected="+rejected);
    }
}

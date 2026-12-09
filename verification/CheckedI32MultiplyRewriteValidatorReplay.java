package dev.oreslang.compiler;

import java.util.Random;
import static dev.oreslang.compiler.CheckedI32MultiplyRewriteValidator.*;

public final class CheckedI32MultiplyRewriteValidatorReplay {
    private static long candidates, proven, retained, witnesses;
    private static void require(boolean ok) { if(!ok) throw new AssertionError(); }
    private static Integer eval(int a,int b,int c,boolean left) {
        try { return left ? Math.multiplyExact(Math.multiplyExact(a,b),c)
                          : Math.multiplyExact(a,Math.multiplyExact(b,c)); }
        catch(ArithmeticException ex) { return null; }
    }
    private static Bounds point(int x) { return new Bounds(x,x); }
    private static long[] ends(Bounds b) { return new long[]{b.lo(),b.hi()}; }
    private static long[] values(Bounds b) { return java.util.stream.LongStream.rangeClosed(b.lo(),b.hi()).toArray(); }
    private static void check(Bounds a,Bounds b,Bounds c,long[] av,long[] bv,long[] cv) {
        candidates++;
        boolean accepted=validate(a,b,c,true)==Decision.PROVEN;
        if(accepted) proven++; else retained++;
        for(long x:av) for(long y:bv) for(long z:cv) {
            Integer l=eval((int)x,(int)y,(int)z,true), r=eval((int)x,(int)y,(int)z,false);
            if(accepted) require(l!=null && l.equals(r));
            witnesses++;
        }
    }
    public static void main(String[] args) {
        for(int l=-3;l<=3;l++) for(int h=l;h<=3;h++)
            for(int m=-3;m<=3;m++) for(int n=m;n<=3;n++)
                for(int p=-3;p<=3;p++) for(int q=p;q<=3;q++) {
                    Bounds a=new Bounds(l,h),b=new Bounds(m,n),c=new Bounds(p,q);
                    check(a,b,c,values(a),values(b),values(c));
                }
        int[] edges={Integer.MIN_VALUE,Integer.MIN_VALUE+1,-46341,-46340,-2,-1,0,1,2,46340,46341,Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        for(int a:edges) for(int b:edges) for(int c:edges)
            check(point(a),point(b),point(c),new long[]{a},new long[]{b},new long[]{c});
        Random rng=new Random(0x4d554cL);
        for(int i=0;i<50000;i++) {
            Bounds[] b=new Bounds[3];
            for(int j=0;j<3;j++) { int x=rng.nextInt(),y=rng.nextInt(); b[j]=new Bounds(Math.min(x,y),Math.max(x,y)); }
            check(b[0],b[1],b[2],ends(b[0]),ends(b[1]),ends(b[2]));
        }
        require(validate(point(Integer.MAX_VALUE),point(2),point(0),true)==Decision.KEEP_ORIGINAL);
        require(validate(point(0),point(2),point(Integer.MAX_VALUE),true)==Decision.KEEP_ORIGINAL);
        require(validate(point(46340),point(46340),point(2),true)==Decision.KEEP_ORIGINAL);
        require(validate(point(Integer.MIN_VALUE),point(-1),point(0),true)==Decision.KEEP_ORIGINAL);
        require(validate(point(1),point(1),point(1),false)==Decision.KEEP_ORIGINAL);
        require(validate(null,point(1),point(1),true)==Decision.KEEP_ORIGINAL);
        require(validate(point(Integer.MIN_VALUE),point(1),point(0),true)==Decision.PROVEN);
        System.out.printf("CHECKED_I32_MULTIPLY_REWRITE_PASS candidates=%d proven=%d retained=%d witnesses=%d controls=7%n",candidates,proven,retained,witnesses);
    }
}

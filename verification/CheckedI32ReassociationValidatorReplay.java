package dev.oreslang.compiler;

import java.util.Random;
import static dev.oreslang.compiler.CheckedI32ReassociationValidator.*;

public final class CheckedI32ReassociationValidatorReplay {
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    private static long candidates, proven, retained, witnesses;
    private static Long eval(int a,int b,int c,boolean left) {
        try { return (long)(left ? Math.addExact(Math.addExact(a,b),c)
                                  : Math.addExact(a,Math.addExact(b,c))); }
        catch (ArithmeticException e) { return null; }
    }
    private static void check(Bounds a,Bounds b,Bounds c,long[] av,long[] bv,long[] cv) {
        candidates++;
        if (validate(a,b,c,true)!=Decision.PROVEN) { retained++; return; }
        proven++;
        for(long x:av) for(long y:bv) for(long z:cv) {
            Long l=eval((int)x,(int)y,(int)z,true), r=eval((int)x,(int)y,(int)z,false);
            require(l!=null && l.equals(r)); witnesses++;
        }
    }
    private static Bounds point(int v) { return new Bounds(v,v); }
    private static long[] ends(Bounds b) { return new long[]{b.lo(),b.hi()}; }
    public static void main(String[] args) {
        for(int l=-3;l<=3;l++) for(int h=l;h<=3;h++)
            for(int m=-3;m<=3;m++) for(int n=m;n<=3;n++)
                for(int p=-3;p<=3;p++) for(int q=p;q<=3;q++) {
                    Bounds a=new Bounds(l,h), b=new Bounds(m,n), c=new Bounds(p,q);
                    check(a,b,c,java.util.stream.LongStream.rangeClosed(l,h).toArray(),
                        java.util.stream.LongStream.rangeClosed(m,n).toArray(),
                        java.util.stream.LongStream.rangeClosed(p,q).toArray());
                }
        int[] edge={Integer.MIN_VALUE,Integer.MIN_VALUE+1,-1,0,1,Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        for(int a:edge) for(int b:edge) for(int c:edge)
            check(point(a),point(b),point(c),new long[]{a},new long[]{b},new long[]{c});
        Random r=new Random(0x4154544fL);
        for(int i=0;i<50000;i++) {
            Bounds[] b=new Bounds[3];
            for(int j=0;j<3;j++) { int x=r.nextInt(),y=r.nextInt(); b[j]=new Bounds(Math.min(x,y),Math.max(x,y)); }
            check(b[0],b[1],b[2],ends(b[0]),ends(b[1]),ends(b[2]));
        }
        require(validate(point(Integer.MAX_VALUE),point(1),point(-1),true)==Decision.KEEP_ORIGINAL);
        require(validate(point(-1),point(1),point(Integer.MAX_VALUE),true)==Decision.KEEP_ORIGINAL);
        require(validate(point(0),point(0),point(0),false)==Decision.KEEP_ORIGINAL);
        require(validate(null,point(0),point(0),true)==Decision.KEEP_ORIGINAL);
        System.out.printf("CHECKED_I32_REWRITE_PASS candidates=%d proven=%d retained=%d witnesses=%d controls=4%n",candidates,proven,retained,witnesses);
    }
}

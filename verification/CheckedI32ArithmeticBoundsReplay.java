package dev.oreslang.compiler;

import java.math.BigInteger;
import java.util.Random;

public final class CheckedI32ArithmeticBoundsReplay {
    private static void require(boolean b) { if (!b) throw new AssertionError(); }
    private static long value(int op,long x,long y) {
        return switch(op) { case 0 -> x+y; case 1 -> x-y; case 2 -> x*y; default -> throw new AssertionError(); };
    }
    private static CheckedI32ArithmeticBounds transfer(int op,long al,long ah,long bl,long bh) {
        return switch(op) {
            case 0 -> CheckedI32ArithmeticBounds.add(al,ah,bl,bh);
            case 1 -> CheckedI32ArithmeticBounds.subtract(al,ah,bl,bh);
            case 2 -> CheckedI32ArithmeticBounds.multiply(al,ah,bl,bh);
            default -> throw new AssertionError();
        };
    }
    private static BigInteger exact(int op,long x,long y) {
        BigInteger a=BigInteger.valueOf(x), b=BigInteger.valueOf(y);
        return switch(op) { case 0 -> a.add(b); case 1 -> a.subtract(b); case 2 -> a.multiply(b); default -> throw new AssertionError(); };
    }
    public static void main(String[] args) {
        long small=0,wide=0,neg=0;
        for(int al=-8;al<=8;al++) for(int ah=al;ah<=8;ah++) {
            var n=CheckedI32ArithmeticBounds.negate(al,ah);
            require(n.lo()==-ah && n.hi()==-al && n.fits()); neg++;
            for(int bl=-8;bl<=8;bl++) for(int bh=bl;bh<=8;bh++) for(int op=0;op<3;op++) {
                long low=Long.MAX_VALUE, high=Long.MIN_VALUE;
                for(int x=al;x<=ah;x++) for(int y=bl;y<=bh;y++) {
                    long v=value(op,x,y); low=Math.min(low,v); high=Math.max(high,v);
                }
                var actual=transfer(op,al,ah,bl,bh);
                require(actual.lo()==low && actual.hi()==high && actual.fits()); small++;
            }
        }
        Random random=new Random(0x4154544fL);
        int[] edges={Integer.MIN_VALUE,Integer.MIN_VALUE+1,-46341,-46340,-1,0,1,46340,46341,Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        for(int i=0;i<50000;i++) {
            long a=i<edges.length*edges.length?edges[i/edges.length]:random.nextInt();
            long b=i<edges.length*edges.length?edges[i%edges.length]:random.nextInt();
            long c=i<edges.length*edges.length?a:random.nextInt();
            long d=i<edges.length*edges.length?b:random.nextInt();
            long al=Math.min(a,c),ah=Math.max(a,c),bl=Math.min(b,d),bh=Math.max(b,d);
            var n=CheckedI32ArithmeticBounds.negate(al,ah);
            require(n.lo()==BigInteger.valueOf(ah).negate().longValueExact() && n.hi()==BigInteger.valueOf(al).negate().longValueExact());
            require(n.fits()==(al!=Integer.MIN_VALUE)); neg++;
            for(int op=0;op<3;op++) {
                BigInteger low=exact(op,al,bl),high=low;
                for(long x:new long[]{al,ah}) for(long y:new long[]{bl,bh}) {
                    var v=exact(op,x,y); low=low.min(v); high=high.max(v);
                }
                var actual=transfer(op,al,ah,bl,bh);
                require(actual.lo()==low.longValueExact() && actual.hi()==high.longValueExact());
                require(actual.fits()==(low.bitLength()<=31 && high.bitLength()<=31)); wide++;
            }
        }
        require(!CheckedI32ArithmeticBounds.add(Integer.MAX_VALUE,Integer.MAX_VALUE,1,1).fits());
        require(!CheckedI32ArithmeticBounds.negate(Integer.MIN_VALUE,Integer.MIN_VALUE).fits());
        require(!CheckedI32ArithmeticBounds.multiply(-46341,46341,-46341,46341).fits());
        System.out.printf("CHECKED_I32_ARITHMETIC_PASS small=%d wide=%d negations=%d%n",small,wide,neg);
    }
}

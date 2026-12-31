package dev.oreslang.compiler;

import java.util.Random;

public final class CheckedI32ScalarRewriteReplay {
    private static long folds, intervals, accepted, witnesses;
    private static void require(boolean b) { if (!b) throw new AssertionError(); }
    private static void fold(int a,int b) {
        for(String op:new String[]{"+","-","*"}) {
            Integer expected;
            try { expected=switch(op) {
                case "+" -> Math.addExact(a,b);
                case "-" -> Math.subtractExact(a,b);
                default -> Math.multiplyExact(a,b);
            }; } catch(ArithmeticException ex) { expected=null; }
            require(java.util.Objects.equals(expected,CheckedI32ScalarRewrite.fold(op,a,b)));
            folds++;
        }
    }
    private static void shift(int lo,int hi,long factor,int[] points) {
        int actual=CheckedI32ScalarRewrite.shift(lo,hi,factor);
        boolean power=factor>0 && factor<=Integer.MAX_VALUE && (factor&(factor-1))==0;
        boolean safe=power && (long)lo*factor>=Integer.MIN_VALUE && (long)hi*factor<=Integer.MAX_VALUE;
        require((actual>=0)==safe); intervals++;
        if(!safe) return;
        require(actual<=30 && (1L<<actual)==factor); accepted++;
        for(int x:points) if(x>=lo && x<=hi) {
            require((x<<actual)==Math.multiplyExact(x,(int)factor)); witnesses++;
        }
    }
    public static void main(String[] args) {
        for(int a=-128;a<=127;a++) for(int b=-128;b<=127;b++) fold(a,b);
        int[] edges={Integer.MIN_VALUE,Integer.MIN_VALUE+1,-1073741824,-46341,-46340,-2,-1,0,1,2,46340,46341,1073741823,Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        for(int a:edges) for(int b:edges) fold(a,b);
        Random rng=new Random(0x5343414c4152L);
        for(int i=0;i<50000;i++) fold(rng.nextInt(),rng.nextInt());
        int[] small=java.util.stream.IntStream.rangeClosed(-16,16).toArray();
        for(int lo=-16;lo<=16;lo++) for(int hi=lo;hi<=16;hi++)
            for(int k=0;k<=30;k++) shift(lo,hi,1L<<k,small);
        for(int i=0;i<edges.length;i++) for(int j=i;j<edges.length;j++)
            for(int k=0;k<=30;k++) shift(edges[i],edges[j],1L<<k,edges);
        for(int i=0;i<50000;i++) {
            int a=rng.nextInt(),b=rng.nextInt();
            int lo=Math.min(a,b),hi=Math.max(a,b);
            shift(lo,hi,1L<<rng.nextInt(31),new int[]{lo,hi,(int)(((long)lo+hi)/2)});
        }
        for(long factor:new long[]{Long.MIN_VALUE,-2,0,3,1L<<31,Long.MAX_VALUE})
            require(CheckedI32ScalarRewrite.shift(-1,1,factor)==-1);
        require(CheckedI32ScalarRewrite.shift(1,0,2)==-1);
        require(CheckedI32ScalarRewrite.shift(Integer.MIN_VALUE-1L,0,2)==-1);
        require(CheckedI32ScalarRewrite.fold("/",1,1)==null);
        require(CheckedI32ScalarRewrite.fold(null,1,1)==null);
        require(CheckedI32ScalarRewrite.fold("*",Long.MAX_VALUE,2)==null);
        System.out.printf("CHECKED_I32_SCALAR_REWRITE_PASS folds=%d intervals=%d accepted=%d witnesses=%d controls=11%n",folds,intervals,accepted,witnesses);
    }
}

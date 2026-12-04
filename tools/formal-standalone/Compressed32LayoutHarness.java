package dev.oreslang.runtime;

import java.math.BigInteger;

final class Compressed32LayoutHarness {
    public static void main(String[] args) {
        long u=0xffffffffL, span=u*8;
        long[] words={0,1,2,0x0fffffffL,0x10000000L,0x10000001L,0x1fffffffL,0x20000000L,0x20000001L,0x7fffffffL,0x80000000L,0xfffffffeL,u,u+1,-1};
        long[] sizes={-1,0,1,7,8,9,64,0x100000000L,span,span+1};
        int checked=0,accepted=0,rejected=0,roundTrips=0;
        for(long w:words){
            long o=(w-1)*8;
            if(w>0&&w<=u){
                if(Integer.toUnsignedLong(ActorCompressed32Reference.encode(o))!=w)throw new AssertionError("round trip");
                roundTrips++;
            }
            for(long cap:new long[]{-1,0,1,0x7fffffffL,0x80000000L,0x100000000L,span,span+1,o-1,o,o+1,o+8})for(long bytes:sizes){
                boolean expected=w>0&&w<=u&&cap>=0&&cap<=span&&bytes>0&&BigInteger.valueOf(o).add(BigInteger.valueOf(bytes)).compareTo(BigInteger.valueOf(cap))<=0;
                try {
                    long got=ActorCompressed32Reference.decodeChecked(w,cap,bytes);
                    if(!expected||got!=o)throw new AssertionError("unexpected admission");
                    accepted++;
                } catch(SecurityException ex){
                    if(expected)throw new AssertionError("unexpected denial",ex);
                    rejected++;
                }
                checked++;
            }
        }
        System.out.printf("COMPRESSED32_LAYOUT_PASS checked=%d accepted=%d rejected=%d roundTrips=%d%n",checked,accepted,rejected,roundTrips);
    }
}

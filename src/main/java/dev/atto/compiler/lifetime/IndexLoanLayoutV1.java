package dev.atto.compiler.lifetime;

import java.util.Optional;

/** Geometry only; caller must prove live allocation identity and complete index coverage. */
public final class IndexLoanLayoutV1 {
    private static final long CAP = 1L << 32;
    private final long base, count, stride, offset, width;
    private IndexLoanLayoutV1(long b,long n,long s,long o,long w) {
        base=b; count=n; stride=s; offset=o; width=w;
    }
    public static Optional<IndexLoanLayoutV1> create(long b,long n,long s,long o,long w) {
        // Java long represents the admitted nonnegative bounded geometry exactly.
        if(b<0||b>CAP||n<=0||s<=0||o<0||o>s||w<=0||w>s-o||n>(CAP-b)/s)
            return Optional.empty();
        return Optional.of(new IndexLoanLayoutV1(b,n,s,o,w));
    }
    public record Bytes(long lo,long hi) {}
    public Optional<Bytes> fieldBytes(long i) {
        if(i<0||i>=count)return Optional.empty();
        long lo=base+i*stride+offset;
        return Optional.of(new Bytes(lo,lo+width));
    }
    private boolean valid(long lo,long hi){return lo>=0&&lo<hi&&hi<=count;}
    public Optional<Boolean> rangesDisjoint(long lo,long hi,long l,long h) {
        if(!valid(lo,hi)||!valid(l,h))return Optional.empty();
        return Optional.of(hi<=l||h<=lo);
    }
    /** Requires a common proven allocation, origin, stride, nominal layout and lifetime. */
    public Optional<Boolean> fieldRangesDisjoint(long lo,long hi,long otherOffset,long otherWidth,long l,long h) {
        if(!valid(lo,hi)||!valid(l,h)||otherOffset<0||otherOffset>stride||otherWidth<=0||otherWidth>stride-otherOffset)
            return Optional.empty();
        return Optional.of(hi<=l||h<=lo||offset+width<=otherOffset||otherOffset+otherWidth<=offset);
    }
}

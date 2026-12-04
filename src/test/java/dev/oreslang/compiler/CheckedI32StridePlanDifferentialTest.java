package dev.oreslang.compiler;

import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercise the production plan against a stepwise widened oracle, not its ceiling formula. */
final class CheckedI32StridePlanDifferentialTest {
    private static final long MIN=Integer.MIN_VALUE,MAX=Integer.MAX_VALUE;
    private record Expected(int trips,long terminal) {}
    private static Expected oracle(int start,int end,int stride,boolean up,boolean subtract) {
        long delta=subtract?-(long)stride:stride;
        if(up?delta<=0:delta>=0) return null;
        long v=start;
        int count=0;
        while(up?v<end:v>end) {
            if(count==64) return null;
            v+=delta;
            if(v<MIN||v>MAX) return null;
            count++;
        }
        return new Expected(count,v);
    }
    private static void check(int start,int end,int stride,boolean up,boolean subtract) {
        var shape=new CheckedI32UnitLoop.Shape("i",null,null,null,up,subtract);
        Expected expected=oracle(start,end,stride,up,subtract);
        if(expected==null) {
            assertThrows(IllegalArgumentException.class,()->CheckedI32UnitLoop.plan(shape,start,end,stride));
        } else {
            var actual=CheckedI32UnitLoop.plan(shape,start,end,stride);
            assertEquals(expected.trips(),actual.trips());
            assertEquals(expected.terminal(),actual.value(actual.trips()));
            long v=start,delta=subtract?-(long)stride:stride;
            for(int k=0;k<actual.trips();k++) {
                assertEquals(v,actual.value(k));
                assertTrue(up?v<end:v>end);
                v+=delta;
            }
        }
    }
    @Test void exhaustiveSmallDomainAndBoundaryProduct() {
        long count=0;
        for(int a=-16;a<=16;a++) for(int b=-16;b<=16;b++)
            for(int d=-8;d<=8;d++) for(boolean up:new boolean[]{false,true})
                for(boolean sub:new boolean[]{false,true}) {check(a,b,d,up,sub);count++;}
        int[] edge={Integer.MIN_VALUE,Integer.MIN_VALUE+1,Integer.MIN_VALUE+64,-65,-64,-1,0,1,64,65,Integer.MAX_VALUE-64,Integer.MAX_VALUE-1,Integer.MAX_VALUE};
        for(int a:edge) for(int b:edge) for(int d:edge)
            for(boolean up:new boolean[]{false,true}) for(boolean sub:new boolean[]{false,true}) {
                check(a,b,d,up,sub); count++;
            }
        assertEquals(82840,count);
        System.out.println("STRIDE_PLAN_EXHAUSTIVE_PASS vectors="+count);
    }
    @Test void deterministicFullWidthAndNearCap() {
        var rng=new SplittableRandom(0x4154544fL);
        for(int k=0;k<65536;k++) {
            int a=rng.nextInt(),b=rng.nextInt(),d=rng.nextInt();
            check(a,b,d,rng.nextBoolean(),rng.nextBoolean());
            // A targeted near-cap distance, clipped to the i32 endpoint domain.
            long end=(long)a+rng.nextInt(-130,131);
            b=(int)Math.max(MIN,Math.min(MAX,end));
            check(a,b,rng.nextInt(-3,4),rng.nextBoolean(),rng.nextBoolean());
        }
        System.out.println("STRIDE_PLAN_RANDOM_PASS vectors=131072");
    }
}

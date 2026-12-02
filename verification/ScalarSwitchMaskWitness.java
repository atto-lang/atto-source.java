import dev.oreslang.ast.ScalarSwitchMask;
public final class ScalarSwitchMaskWitness {
    public static void main(String[] args) {
        long[] starts = {Long.MIN_VALUE, Long.MIN_VALUE+1, -130,-64,-1,0,61,127,Long.MAX_VALUE-127};
        int[] strides = {1,2,3,7,11,15,16};
        long checks=0, groups=0, rejected=0;
        for(long lo: starts) for(int width=1;width<=128;width++) {
            if(lo>Long.MAX_VALUE-(width-1)) continue;
            for(int stride:strides) {
                int count=(width-1)/stride+1;
                long[] labels=new long[count];
                for(int i=0;i<count;i++) labels[i]=lo+(long)i*stride;
                var plan=ScalarSwitchMask.compile(labels);
                if(count<8||count>64) { if(plan!=null) throw new AssertionError("admitted size"); rejected++;continue; }
                if(plan==null) throw new AssertionError("rejected bounded group");
                for(int i=0;i<width;i++) { check(plan,labels,lo+i);checks++; }
                for(long x:new long[]{Long.MIN_VALUE,Long.MAX_VALUE,lo-1,lo+width,lo-128,lo+width+127}) {check(plan,labels,x);checks++;}
                groups++;
            }
        }
        if(ScalarSwitchMask.compile(new long[]{Long.MIN_VALUE,-128,-64,0,64,128,256,Long.MAX_VALUE})!=null)throw new AssertionError("wide");
        System.out.printf("JAVA_MASK_REFERENCE groups=%d checks=%d rejected=%d%n",groups,checks,rejected);
    }
    static void check(ScalarSwitchMask.Plan plan,long[] labels,long value) {
        boolean expected=false;for(long x:labels)if(x==value)expected=true;
        if(plan.matches(value)!=expected)throw new AssertionError(value);
    }
}

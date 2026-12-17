package dev.atto.compiler.lifetime;

import java.util.Arrays;
import java.util.Optional;

/** Trusted compiler-host facts only; not a body verifier, guest ABI or capability. */
public final class SharedReturnLifetimeV1 {
    private SharedReturnLifetimeV1() {}
    public enum Status { ACCEPTED, INFEASIBLE, UNPROVEN_ORIGIN }
    public record Result(Status status, long[] regions, long originSlots) {
        public Result { regions = regions.clone(); }
        @Override public long[] regions() { return regions.clone(); }
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("E_LIFETIME_REGION_INPUT");
    }

    /** Instantiate fresh shared-return regions. Caller must supply complete proven body origins.
     * Each edge {longer, shorter} denotes universal outlives. Runtime and mutable loans excluded.
     */
    public static Result instantiate(int points, int binders, int[] inputBinders,
            int resultBinder, int[] origins, int[][] edges,
            long[] required, long[] allowed, long resultUses) {
        if (points<1 || points>64 || binders<1 || binders>64 || inputBinders==null
                || origins==null || edges==null || required==null || allowed==null
                || inputBinders.length<1 || inputBinders.length>64
                || required.length!=inputBinders.length || allowed.length!=inputBinders.length
                || origins.length<1 || origins.length>inputBinders.length
                || resultBinder<0 || resultBinder>=binders || edges.length>4096) throw invalid();
        // Own a stable snapshot of compiler facts; API requires no concurrent mutation.
        int[] inputs=inputBinders.clone(), slots=origins.clone();
        long[] req=required.clone(), upperInputs=allowed.clone();
        int[][] bounds=new int[edges.length][2];
        long mask=points==64 ? -1L : (1L<<points)-1;
        if ((resultUses & ~mask)!=0) throw invalid();
        for (int i=0;i<inputs.length;i++)
            if (inputs[i]<0 || inputs[i]>=binders || ((req[i]|upperInputs[i])&~mask)!=0) throw invalid();
        for (int i=0;i<edges.length;i++) {
            int[] edge=edges[i];
            if(edge==null||edge.length!=2||edge[0]<0||edge[0]>=binders||edge[1]<0||edge[1]>=binders) throw invalid();
            bounds[i][0]=edge[0]; bounds[i][1]=edge[1];
        }
        long originMask=0;
        for (int slot:slots) {
            if(slot<0||slot>=inputs.length||(originMask&(1L<<slot))!=0)throw invalid();
            originMask|=1L<<slot;
        }
        long reaches=1L<<resultBinder;
        for(int pass=0;pass<binders;pass++){
            long previous=reaches;
            for(int[] edge:bounds)if((reaches&(1L<<edge[1]))!=0)reaches|=1L<<edge[0];
            if(previous==reaches)break;
        }
        for(int slot:slots)
            if((reaches&(1L<<inputs[slot]))==0)return new Result(Status.UNPROVEN_ORIGIN,new long[0],0);
        long[] lower=new long[binders], upper=new long[binders];
        Arrays.fill(upper,mask);
        for(int i=0;i<inputs.length;i++){
            lower[inputs[i]]|=req[i]; upper[inputs[i]]&=upperInputs[i];
        }
        lower[resultBinder]|=resultUses;
        Optional<long[]> regions=LifetimeRegionsV1.solve(points,lower,upper,bounds);
        return regions.isEmpty() ? new Result(Status.INFEASIBLE,new long[0],0)
            : new Result(Status.ACCEPTED,regions.orElseThrow(),originMask);
    }
}

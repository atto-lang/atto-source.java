package dev.oreslang.compiler;

public final class CheckedI32DivisionBoundsReplay {
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        long admitted=0, denied=0, witnesses=0;
        for (int al=-12;al<=12;al++) for(int ah=al;ah<=12;ah++)
            for(int bl=-12;bl<=12;bl++) for(int bh=bl;bh<=12;bh++) {
                if(bl<=0 && bh>=0) {
                    try { CheckedI32DivisionBounds.divide(al,ah,bl,bh); throw new AssertionError(); }
                    catch(IllegalArgumentException expected) { denied++; }
                } else {
                    var actual=CheckedI32DivisionBounds.divide(al,ah,bl,bh);
                    long lo=Long.MAX_VALUE, hi=Long.MIN_VALUE;
                    for(int a=al;a<=ah;a++) for(int b=bl;b<=bh;b++) {
                        long q=a/b; lo=Math.min(lo,q); hi=Math.max(hi,q); witnesses++;
                    }
                    require(actual.lo()==lo && actual.hi()==hi); admitted++;
                }
            }
        long[] edges={Integer.MIN_VALUE,Integer.MIN_VALUE+1L,-46341,-2,-1,0,1,2,46341,Integer.MAX_VALUE-1L,Integer.MAX_VALUE};
        long edgeCases=0, edgeDenied=0;
        for(int i=0;i<edges.length;i++) for(int j=i;j<edges.length;j++)
            for(int k=0;k<edges.length;k++) for(int m=k;m<edges.length;m++) {
                long al=edges[i],ah=edges[j],bl=edges[k],bh=edges[m];
                boolean unsafe=(bl<=0 && bh>=0)||(al==Integer.MIN_VALUE && bl<=-1 && bh>=-1);
                if(unsafe) {
                    try { CheckedI32DivisionBounds.divide(al,ah,bl,bh); throw new AssertionError(); }
                    catch(IllegalArgumentException expected) { edgeDenied++; }
                } else {
                    var actual=CheckedI32DivisionBounds.divide(al,ah,bl,bh);
                    long lo=Long.MAX_VALUE,hi=Long.MIN_VALUE;
                    for(int a=i;a<=j;a++) for(int b=k;b<=m;b++) {
                        long q=edges[a]/edges[b]; lo=Math.min(lo,q); hi=Math.max(hi,q); witnesses++;
                    }
                    require(actual.lo()==lo && actual.hi()==hi); edgeCases++;
                }
            }
        System.out.printf("CHECKED_I32_DIVISION_BOUNDS_PASS admitted=%d denied=%d edge_admitted=%d edge_denied=%d witnesses=%d%n",admitted,denied,edgeCases,edgeDenied,witnesses);
    }
}

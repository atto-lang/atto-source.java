package dev.oreslang.runtime;

import java.util.List;
import dev.oreslang.runtime.HeterogeneousDataLayout.Field;
import dev.oreslang.runtime.HeterogeneousDataLayout.Kind;
import dev.oreslang.runtime.HeterogeneousDataLayout.Plan;
import dev.oreslang.runtime.HeterogeneousDataLayout.QuotaProfile;

public final class HeterogeneousQuotaProfileChecks {
    private static long cases, decisions, addresses, gaps;
    private static void require(boolean ok) { if (!ok) throw new AssertionError("quota profile mismatch"); }
    private static void check(Kind kind, long rows, List<Field> fields, int lanes, List<List<Integer>> groups) {
        long max=Long.MAX_VALUE;
        var base=new Plan(kind,rows,fields,lanes,groups,max,max);
        long extent=base.physicalBytes(), reserved=extent;
        while(reserved%base.allocationAlignment()!=0) reserved++;
        require(base.quotaProfile()==QuotaProfile.OCCUPIED && base.chargedBytes()==extent);
        if(reserved!=extent) gaps++;
        for(long quota:new long[]{Math.max(0,extent-1),extent,Math.max(0,reserved-1),reserved,max})
            for(var profile:QuotaProfile.values()) {
                long charge=profile==QuotaProfile.OCCUPIED?extent:reserved;
                boolean admitted=false;
                try {
                    var p=new Plan(kind,rows,fields,lanes,groups,max,quota,profile);
                    admitted=true;
                    require(p.chargedBytes()==charge && p.physicalBytes()==extent && p.quotaProfile()==profile);
                    for(long r=0;r<rows;r++)for(int j=0;j<fields.size();j++) {
                        require(p.absoluteAddress(r,j)==base.absoluteAddress(r,j));addresses++;
                    }
                } catch(IllegalStateException expected) { /* quota rejection */ }
                require(admitted==(quota>=charge));decisions++;
            }
        cases++;
    }
    public static void run() {
        cases=decisions=addresses=gaps=0;
        for(int a=1;a<=4096;a*=2)for(int b=1;b<=4096;b*=2)for(long n:new long[]{0,1,3,9,33}) {
            var f=List.of(new Field(Math.min(a,2),a),new Field(Math.min(b,4),b),new Field(1,1));
            check(Kind.AOS,n,f,1,List.of());check(Kind.SOA,n,f,1,List.of());
            for(int w=1;w<=1024;w*=2)check(Kind.AOSOA,n,f,w,List.of());
            check(Kind.SOAOS,n,f,1,List.of(List.of(2,0),List.of(1)));
            check(Kind.SOAOS,n,f,1,List.of(List.of(0),List.of(1,2)));
        }
        long max=Long.MAX_VALUE;
        var wide=List.of(new Field(8,8),new Field(4,4),new Field(4,4),new Field(4,4),new Field(1,1),new Field(1,1),new Field(1,1));
        var limit=new Plan(Kind.SOA,max/23,wide);
        require(limit.chargedBytes()==max-2);
        try {new Plan(Kind.SOA,max/23,wide,1,List.of(),max,max,QuotaProfile.ALIGNED_RESERVATION);throw new AssertionError("rounded overflow admitted");}
        catch(IllegalStateException expected) { /* expected */ }
        try {new Plan(Kind.AOS,0,List.of(new Field(1,1)),1,List.of(),max,max,null);throw new AssertionError("null profile admitted");}
        catch(NullPointerException expected) { /* expected */ }
        try {new Plan(Kind.SOA,2,List.of(new Field(8,8),new Field(1,1)),1,List.of(),15,max,QuotaProfile.ALIGNED_RESERVATION);throw new AssertionError("segment cap bypassed");}
        catch(IllegalStateException expected) { /* expected */ }
        require(cases==12675 && decisions==126750 && addresses==2098980 && gaps==1280);
        System.out.println("JAVA_QUOTA_PROFILE_PASS cases="+cases+" decisions="+decisions+" addresses="+addresses+" gaps="+gaps);
    }
    public static void main(String[] args) { run(); }
}

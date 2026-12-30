package dev.oreslang.compiler;
import java.util.*;
/** Actual ranked-graph decisions and every candidate certificate decision. */
public final class CbcRankTraceV1Probe {
    public static void main(String[] args){
        for(int mask=0;mask<65536;mask++){
            CbcRankedExitMirV1.Checked checked;
            try{checked=CbcRankedExitMirV1.validate(List.of(),CbcRankedExitMirV1Probe.graph(mask),"entry",Set.of("A"));}
            catch(IllegalArgumentException e){System.out.println(mask+"\tREJECT");continue;}
            StringBuilder row=new StringBuilder().append(mask).append("\t");
            for(int i=0;i<4;i++)row.append(checked.ranks().get("p"+i));
            row.append("\t");
            for(int code=0;code<256;code++){
                var ranks=new HashMap<String,Integer>();
                for(int i=0;i<4;i++)ranks.put("p"+i,(code>>(2*i))&3);
                row.append(CbcRankedExitMirV1.check(checked.unified(),ranks)?'1':'0');
            }
            System.out.println(row);
        }
    }
}

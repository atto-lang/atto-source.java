package dev.oreslang.compiler;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.Channel;
import static dev.oreslang.compiler.CbcRankCandidateWireV1.Identity;

/** Exact-order fingerprint of a freshly checked restricted MIR, not source provenance. */
public final class CbcRankCandidateMirV1 {
    private CbcRankCandidateMirV1() {}
    // Length-prefixed UTF-16 code units, including unpaired surrogates; no lossy UTF-8 conversion.
    private static void text(DataOutputStream out,String s)throws IOException{
        out.writeInt(s.length());out.writeChars(s);
    }
    public static String mirDigest(CbcUnifiedExitMirV1.Checked graph){
        Objects.requireNonNull(graph);
        try{
            var hash=MessageDigest.getInstance("SHA-256");
            try(var out=new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(),hash))){
                text(out,"atto-cbc-unified-mir-exact-v1");
                var nominal=graph.nominal();var occupancy=nominal.graph().ownership();
                text(out,occupancy.entry());
                out.writeInt(occupancy.symbols().size());
                for(var s:occupancy.symbols()){text(out,s.name());text(out,s.type().name());}
                var types=new TreeSet<>(nominal.types());out.writeInt(types.size());
                for(String type:types)text(out,type);
                out.writeInt(nominal.nodes().size());
                for(var typed:nominal.nodes()){
                    var n=typed.node();text(out,n.id());text(out,n.channel().name());text(out,n.exit().name());text(out,typed.pending());
                    out.writeInt(n.operations().size());
                    for(var op:n.operations()){text(out,op.op().name());text(out,op.symbol());}
                    out.writeInt(n.edges().size());
                    for(int i=0;i<n.edges().size();i++){
                        var e=n.edges().get(i);text(out,e.target());text(out,e.event().name());text(out,typed.edgeTags().get(i));
                    }
                }
            }
            return HexFormat.of().formatHex(hash.digest());
        }catch(NoSuchAlgorithmException|IOException e){throw new IllegalStateException("MIR digest unavailable",e);}
    }
    private static Identity identity(CbcUnifiedExitMirV1.Checked graph,String source,String compiler,String configuration){
        return new Identity(mirDigest(graph),source,compiler,configuration);
    }
    public static byte[] export(CbcRankedExitMirV1.Checked checked,String source,String compiler,String configuration){
        var graph=checked.unified();var nodes=graph.nominal().nodes();int[] ranks=new int[nodes.size()];
        for(int i=0;i<ranks.length;i++)ranks[i]=checked.ranks().getOrDefault(nodes.get(i).node().id(),-1);
        return CbcRankCandidateWireV1.encode(identity(graph,source,compiler,configuration),ranks);
    }
    /** Caller must derive the three external digests from trusted current inputs.
     * A successful result checks only the rank predicate against this verified MIR. */
    public static Map<String,Integer> recheck(CbcUnifiedExitMirV1.Checked graph,byte[] wire,String source,String compiler,String configuration){
        var nodes=graph.nominal().nodes();
        int[] decoded=CbcRankCandidateWireV1.decode(wire,identity(graph,source,compiler,configuration),nodes.size());
        var ranks=new HashMap<String,Integer>();
        for(int i=0;i<decoded.length;i++){
            var n=nodes.get(i).node();
            if(n.channel()==Channel.NORMAL){if(decoded[i]!=-1)throw new IllegalArgumentException("normal node rank");}
            else ranks.put(n.id(),decoded[i]);
        }
        if(!CbcRankedExitMirV1.check(graph,ranks))throw new IllegalArgumentException("invalid rank certificate");
        return Map.copyOf(ranks);
    }
}

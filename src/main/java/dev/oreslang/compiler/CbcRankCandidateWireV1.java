package dev.oreslang.compiler;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Objects;

/** Versioned opaque rank candidate. Decoding never confers proof authority. */
public final class CbcRankCandidateWireV1 {
    private CbcRankCandidateWireV1() {}
    private static final byte[] MAGIC="CBCRANK1".getBytes(StandardCharsets.US_ASCII);
    private static final int HEADER=8+4*32+4;
    public static final int MAX_NODES=4097;
    public record Identity(String mir,String source,String compiler,String configuration) {
        public Identity {
            for(String s:new String[]{mir,source,compiler,configuration}) {
                if(s==null||s.length()!=64||!s.chars().allMatch(c->c>='0'&&c<='9'||c>='a'&&c<='f'))throw bad("digest");
            }
        }
    }
    private static void header(ByteBuffer b,Identity id,int n){
        b.put(MAGIC);
        for(String s:new String[]{id.mir(),id.source(),id.compiler(),id.configuration()})b.put(HexFormat.of().parseHex(s));
        b.putInt(n);
    }
    private static boolean validRank(int rank,int n){return rank>=-1&&rank<n;}
    public static byte[] encode(Identity id,int[] input){
        Objects.requireNonNull(id);
        if(input==null||input.length>MAX_NODES)throw bad("node count");
        int[] ranks=input.clone();
        ByteBuffer b=ByteBuffer.allocate(HEADER+4*ranks.length);
        header(b,id,ranks.length);
        for(int rank:ranks){if(!validRank(rank,ranks.length))throw bad("rank");b.putInt(rank);}
        return b.array();
    }
    public static int[] decode(byte[] input,Identity expected,int n){
        Objects.requireNonNull(expected);
        if(n<0||n>MAX_NODES||input==null||input.length!=HEADER+4*n)throw bad("wire length");
        ByteBuffer b=ByteBuffer.wrap(input.clone());
        ByteBuffer prefix=ByteBuffer.allocate(HEADER);header(prefix,expected,n);
        for(byte v:prefix.array())if(b.get()!=v)throw bad("identity or version");
        int[] ranks=new int[n];
        for(int i=0;i<n;i++){ranks[i]=b.getInt();if(!validRank(ranks[i],n))throw bad("rank");}
        return ranks;
    }
    private static IllegalArgumentException bad(String m){return new IllegalArgumentException("E_CBC_RANK_WIRE: "+m);}
}

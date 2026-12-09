package dev.oreslang.compiler;
import java.io.IOException;
import java.util.HexFormat;
import static dev.oreslang.compiler.CbcRankCandidateWireV1.*;
/** Canonical raw wire records for independent codec parity. */
public final class CbcRankWireTraceV1Probe {
    public static void main(String[] args) throws IOException {
        byte[] all=new byte[128];for(int i=0;i<all.length;i++)all[i]=(byte)(i*37+11);
        var hex=HexFormat.of();
        var id=new Identity(hex.formatHex(all,0,32),hex.formatHex(all,32,64),hex.formatHex(all,64,96),hex.formatHex(all,96,128));
        for(int n=0;n<=5;n++){
            int count=1;for(int i=0;i<n;i++)count*=n+1;
            for(int k=0;k<count;k++){
                int[] ranks=new int[n];int v=k;for(int i=0;i<n;i++){ranks[i]=v%(n+1)-1;v/=n+1;}
                System.out.write(encode(id,ranks));
            }
        }
        int[] max=new int[MAX_NODES];java.util.Arrays.fill(max,MAX_NODES-1);
        System.out.write(encode(id,max));System.out.flush();
        if(System.out.checkError())throw new IOException("trace output failed");
    }
}

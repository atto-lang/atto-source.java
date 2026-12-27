import java.security.MessageDigest;
import java.util.HexFormat;

public final class MobileCapabilityTranscript {
    static void emit(MessageDigest md,long v){for(int b=0;b<8;b++)md.update((byte)(v>>>(8*b)));}
    public static void main(String[] args)throws Exception{
        MobileCapabilityGate g=new MobileCapabilityGate();MessageDigest md=MessageDigest.getInstance("SHA-256");long owner=0;long[] out=new long[257];
        for(int cap=1;cap<=3;cap++)for(int trace=0;trace<32768;trace++){
            owner++;emit(md,g.open(0,owner,cap,5));long first=-1;int x=trace;
            for(int i=0;i<5;i++){
                int e=x%8;x/=8;int r;
                if(e<2){r=g.issue(0,owner,e*2,out);emit(md,r);if(r==1){emit(md,out[0]);if(first==-1)first=out[0];}}
                else if(e==2)emit(md,g.finish(0,owner,first));
                else {r=e==3?g.revoke(0,owner,2,out):g.transition(0,owner,e-4,out);emit(md,r);if(r==1){emit(md,out[0]);for(int j=1;j<=out[0];j++)emit(md,out[j]);}}
            }
            int r=g.transition(0,owner,3,out);emit(md,r);emit(md,out[0]);for(int j=1;j<=out[0];j++)emit(md,out[j]);emit(md,g.releaseQuiesced(0,owner));
        }
        System.out.println(HexFormat.of().formatHex(md.digest()));
    }
}

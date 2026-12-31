import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
public final class ScopedReconcileTest {
    static void check(boolean b){if(!b)throw new AssertionError();}
    static void emit(MessageDigest md,long v){for(int i=0;i<8;i++)md.update((byte)(v>>>(i*8)));}
    public static void main(String[] args)throws Exception{
        byte[] d=new byte[16],foreign=new byte[16];Arrays.fill(d,(byte)7);Arrays.fill(foreign,(byte)8);
        ScopedReconcile g=new ScopedReconcile(d,12);MessageDigest md=MessageDigest.getInstance("SHA-256");int steps=0;
        for(int h=0;h<4096;h++){long e=h+1;int state=1;
            for(int j=0;j<8;j++){int op=(h>>((j%6)*2))&3;if(op==0&&state==1)state=2;if(op==1&&state==2)state=3;
                int[] got={g.query(d,12,e,e,state),g.query(d,11,e,e,state),g.query(foreign,12,e,e,state),g.query(d,12,e+1,e,state),g.query(d,12,0,e,state)};
                check(Arrays.equals(got,new int[]{state,-3,-3,0,-1}));for(int r:got){emit(md,r);steps++;}
            }
        }
        check(g.query(d,12,-1L,Long.MAX_VALUE,3)==0);check(g.query(d,12,-1L,-1L,3)==3);
        d[0]=8;check(g.query(d,12,1,1,3)==-3);
        String hash=HexFormat.of().formatHex(md.digest());check(hash.equals("869c9b21736fee86a09c94940f83ff782ff584d7dd52de34943551ebdca3c74e"));System.out.println("SCOPED_JVM_PASS 4096 "+steps+" "+hash);
    }
}

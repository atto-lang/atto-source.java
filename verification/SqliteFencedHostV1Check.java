package dev.oreslang.runtime;
import java.nio.file.Files;
import java.nio.file.Path;

public final class SqliteFencedHostV1Check {
    private static int checks;
    private static void check(boolean ok) { checks++; if (!ok) throw new AssertionError("check " + checks); }
    private static void rejects(Runnable action) {
        boolean denied=false; try { action.run(); } catch (IllegalStateException | IllegalArgumentException e) { denied=true; }
        check(denied);
    }
    private static void same(SqliteFencedHostV1.Result r, int gate, int store) { check(r.gate()==gate && r.store()==store); }
    public static void main(String[] args) throws Exception {
        Path path=Files.createTempFile("atto-jni-fenced-", ".db");
        byte[] d=new byte[32], payload={1,2,3};
        try (var old=SqliteFencedHostV1.open(path.toString(),1,2,1,3,4)) {
            same(old.put("op",d,"k",0,payload,2,4),0,0);
            same(old.put("op",d,"k",0,payload,2,4),0,1);
            rejects(() -> old.put("op\0",d,"k",0,payload,2,4));
            rejects(() -> old.put("op",d,"\ud800",0,payload,2,4));
            rejects(() -> old.put("op",new byte[31],"k",0,payload,2,4));
            rejects(() -> SqliteFencedHostV1.open(path.toString(),8,2,2,4,5));
            rejects(() -> SqliteFencedHostV1.open(path.toString(),1,2,1,4,5));
            try (var next=SqliteFencedHostV1.open(path.toString(),1,2,2,4,5)) {
                same(old.put("stale",d,"k",1,new byte[0],2,4),4,10);
                same(next.put("op",d,"k",0,payload,2,4),0,1);
                same(next.put("op",d,"k",0,new byte[]{9},2,4),0,3);
                same(next.put("too-large",d,"k",1,new byte[]{1,2},2,4),0,9);
                same(next.put("new",d,"k",1,new byte[]{7},2,4),0,0);
                same(next.put("full",d,"k",2,new byte[0],2,4),0,9);
            }
            rejects(() -> SqliteFencedHostV1.open(path.toString(),1,2,2,5,6));
        }
        var last=SqliteFencedHostV1.open(path.toString(),1,2,3,5,6);
        same(last.put("new",d,"k",1,new byte[]{7},2,4),0,1);
        last.close();last.close();rejects(() -> last.put("closed",d,"k",2,payload,2,4));
        Files.delete(path);
        System.out.println("PASS Java JNI actual fenced SQLite: "+checks+" assertions");
    }
}

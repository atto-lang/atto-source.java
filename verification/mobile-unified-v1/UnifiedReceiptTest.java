import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;
public final class UnifiedReceiptTest {
    private static void check(boolean b){if(!b)throw new AssertionError();}
    private static void emit(MessageDigest m,long v){for(int i=0;i<8;i++)m.update((byte)(v>>>(8*i)));}
    public static void main(String[] args)throws Exception{
        UnifiedReceipt g=new UnifiedReceipt();long[] out=new long[4];long h=0,steps=0;MessageDigest md=MessageDigest.getInstance("SHA-256");
        Pattern pat=Pattern.compile("\\[([0-9]+),(-?[0-9]+),([0-9]+)\\]");
        try(var lines=Files.lines(Path.of(args[0]))){var iter=lines.iterator();while(iter.hasNext()){
            check(g.reserve(1,h,7,out)==1);long e=out[0];check(e==h+1);var matcher=pat.matcher(iter.next());int n=0;
            while(matcher.find()){int k=Integer.parseInt(matcher.group(1)),expected=Integer.parseInt(matcher.group(2));long count=Long.parseLong(matcher.group(3));
                int r=switch(k){case 0->g.request(e);case 1->g.claim(e,out);case 2->g.done(e);case 3->g.terminal(e,42);case 4->g.closeClaim(e,out);case 5->g.closed(e);case 6->g.peek(e,out);case 7->g.apply(e,1,h,42);case 8->g.ack(e,1,h);case 9->g.forget(e,1,h);case 10->g.ack(e,2,h);case 11->g.apply(e,1,h,43);default->throw new AssertionError();};
                check(r==expected);if((k==1||k==4)&&r==1)check(out[0]==7);if(k==6&&r==1)check(out[0]==e&&out[1]==1&&out[2]==h&&out[3]==42);check(g.count(out)==1&&out[0]==count);emit(md,r);emit(md,count);steps++;n++;}
            check(n>0);h++;}}
        check(h==29008&&steps==565115);String digest=HexFormat.of().formatHex(md.digest());check(digest.equals("70b19c23f7f6d8f93150289d19de3023d2f8a0c878652e0cb53b4628fc1363b2"));System.out.println("UNIFIED_JVM_PASS "+h+" "+steps+" "+digest);
        final UnifiedReceipt gate=new UnifiedReceipt();long[] ids=new long[256];for(int i=0;i<256;i++){check(gate.reserve(1,i,i,out)==1);long e=out[0];ids[i]=e;check(gate.terminal(e,42)==1&&gate.closeClaim(e,out)==1&&gate.closed(e)==1&&gate.apply(e,1,i,42)==1&&gate.ack(e,1,i)==1);}
        check(gate.reserve(2,0,0,out)==0);for(int i=0;i<256;i++){check(gate.ack(ids[i],1,i)==2&&gate.forget(ids[i],2,i)==0&&gate.forget(ids[i],1,i)==1&&gate.ack(ids[i],1,i)==0);}
        for(long t=0;t<1000;t++){final long ticket=t;check(gate.reserve(2,t,7,out)==1);final long e=out[0];check(gate.terminal(e,42)==1&&gate.closeClaim(e,out)==1&&gate.closed(e)==1&&gate.apply(e,2,t,42)==1);int[] result=new int[2];CountDownLatch go=new CountDownLatch(1);Thread[] threads=new Thread[2];
            for(int i=0;i<2;i++){final int ix=i;threads[i]=new Thread(()->{try{go.await();int r;while((r=gate.ack(e,2,ticket))==UnifiedReceipt.BUSY)Thread.onSpinWait();result[ix]=r;}catch(InterruptedException ex){Thread.currentThread().interrupt();result[ix]=-99;}});threads[i].start();}
            go.countDown();for(Thread thread:threads)thread.join();check((result[0]==1&&result[1]==2)||(result[1]==1&&result[0]==2));check(gate.forget(e,2,t)==1);}
        check(gate.count(out)==1&&out[0]==1256);System.out.println("UNIFIED_JVM_ACK_RACE_PASS 1000 CAPACITY_PASS 256");
    }
}

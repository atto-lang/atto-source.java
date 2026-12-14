import dev.oreslang.runtime.StdinDescriptorBroker;
import dev.oreslang.runtime.StdinLeaseHost;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import static dev.oreslang.runtime.StdinDescriptorBroker.Action.*;
import static dev.oreslang.runtime.StdinDescriptorBroker.Completion.*;
import static dev.oreslang.runtime.StdinLeaseHost.Kind.*;
import static dev.oreslang.runtime.StdinLeaseHost.Status.*;

public class StdinDescriptorBrokerProbe {
    static void check(boolean ok) { if(!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        byte[] input="😀\r\n\nlast".getBytes(StandardCharsets.UTF_8);
        for(int cut=1;cut<6;cut++) {
            var b=new StdinDescriptorBroker(8,16); var a=b.claim(STREAM).token();
            check(b.request(a).status()==PENDING); var t=b.drive(); check(t.action()==READ_CHUNK);
            check(b.drive().action()==IDLE && b.cancel(a));
            byte[] prefix=Arrays.copyOf(input,cut);
            check(b.completeChunk(t.ticket(),prefix,false)==ACCEPTED); Arrays.fill(prefix,(byte)99);
            check(b.drive().action()==IDLE && b.retainedBytes()==cut);
            var s=b.claim(STREAM).token(); check(b.request(s).status()==PENDING);
            var u=b.drive(); check(u.action()==READ_CHUNK && u.ticket()!=t.ticket());
            check(b.completeChunk(t.ticket(),new byte[]{10},false)==STALE);
            check(b.completeChunk(u.ticket(),Arrays.copyOfRange(input,cut,input.length),false)==ACCEPTED);
            check(b.drive().action()==PUBLISHED && b.poll(a).status()==STALE_LEASE);
            var r=b.poll(s); check(r.status()==RECORD && r.record().equals("😀"));
            check(b.request(s).status()==PENDING && b.drive().action()==PUBLISHED);
            r=b.poll(s); check(r.status()==RECORD && r.record().isEmpty());
            check(b.request(s).status()==PENDING); var v=b.drive(); check(v.action()==READ_CHUNK);
            check(b.completeChunk(v.ticket(),null,false)==ACCEPTED && b.drive().action()==PUBLISHED);
            r=b.poll(s); check(r.status()==RECORD && r.record().equals("last"));
            check(b.request(s).status()==PENDING && b.drive().action()==PUBLISHED && b.poll(s).status()==EOF);
            b.revoke();check(b.quiescent() && b.retainedBytes()==0);
        }
        var x=new StdinDescriptorBroker(8,4);var y=new StdinDescriptorBroker(8,4);
        var a=x.claim(READ).token();var b=y.claim(READ).token();x.request(a);y.request(b);
        var p=x.drive();var q=y.drive();check(p.ticket()!=q.ticket());
        check(x.completeChunk(q.ticket(),new byte[]{10},false)==STALE);
        x.revoke();check(!x.quiescent());check(x.completeChunk(p.ticket(),input,false)==ACCEPTED && x.quiescent());
        check(y.completeChunk(q.ticket(),input,false)==ACCEPTED && y.poll(b).status()==SOURCE_FAILURE);
        y.revoke();check(y.quiescent());
        var z=new StdinDescriptorBroker(8,8);var l=z.claim(READ).token();z.request(l);var c=z.drive();
        check(z.completeChunk(c.ticket(),new byte[]{65},false)==ACCEPTED);z.revoke();check(z.quiescent() && z.retainedBytes()==0);
        var bad=new StdinDescriptorBroker(8,8);var k=bad.claim(READ).token();bad.request(k);var w=bad.drive();
        check(bad.completeChunk(w.ticket(),new byte[]{(byte)255,10},false)==ACCEPTED);
        check(bad.drive().action()==PUBLISHED && bad.poll(k).status()==INVALID_RECORD);
        System.out.println("PASS 5 split/cancel histories, defensive copy, cross/stale tickets, EOF, revoke, quota, UTF-8");
    }
}

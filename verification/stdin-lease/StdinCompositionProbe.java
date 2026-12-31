import dev.oreslang.runtime.StdinByteFramer;
import dev.oreslang.runtime.StdinLeaseHost;
import java.nio.charset.StandardCharsets;
import static dev.oreslang.runtime.StdinLeaseHost.Kind.*;
import static dev.oreslang.runtime.StdinLeaseHost.Status.*;

public class StdinCompositionProbe {
    static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        byte[] input = "😀\r\n\nlast".getBytes(StandardCharsets.UTF_8);
        int cases = 0;
        for (int cut = 0; cut < 6; cut++) for (boolean successor : new boolean[]{false,true}) {
            var host = new StdinLeaseHost(8); var frame = new StdinByteFramer(8);
            var a = host.claim(STREAM).token(); require(host.request(a).status() == PENDING);
            var p = host.start().ticket();
            require(frame.feed(input,0,cut).status() == StdinByteFramer.Status.NEED_INPUT);
            require(host.cancel(a)); StdinLeaseHost.Lease b = null;
            if (successor) {
                b = host.claim(READ).token(); require(host.request(b).status() == PENDING);
                require(host.start().ticket() == null);
            }
            var step = frame.feed(input,cut,input.length-cut);
            require(step.status() == StdinByteFramer.Status.RECORD && step.consumed() == 6-cut);
            require(host.complete(p,frame.record(),false) == OK && frame.acknowledge());
            require(host.complete(p,null,false) == STALE_PHYSICAL && host.poll(a).status() == STALE_LEASE);
            if (!successor) { require(host.accounting().stagedBytes() == 4); b = host.claim(READ).token(); }
            var r = successor ? host.poll(b) : host.request(b);
            require(r.status() == RECORD && r.record().equals("😀"));
            var s = host.claim(STREAM).token(); require(host.request(s).status() == PENDING);
            p = host.start().ticket(); step = frame.feed(input,6,input.length-6);
            require(step.status() == StdinByteFramer.Status.RECORD && step.consumed() == 1);
            require(host.complete(p,frame.record(),false) == OK && frame.acknowledge());
            r = host.poll(s); require(r.status() == RECORD && r.record().isEmpty());
            require(host.request(s).status() == PENDING); p = host.start().ticket();
            require(frame.feed(input,7,input.length-7).status() == StdinByteFramer.Status.NEED_INPUT);
            require(frame.finish() == StdinByteFramer.Status.RECORD);
            require(host.complete(p,frame.record(),false) == OK && frame.acknowledge());
            r = host.poll(s); require(r.status() == RECORD && r.record().equals("last"));
            require(host.request(s).status() == PENDING); p = host.start().ticket();
            require(frame.finish() == StdinByteFramer.Status.EOF && host.complete(p,null,false) == OK);
            require(host.poll(s).status() == EOF && !host.accounting().physical() && !host.accounting().staged());
            cases++;
        }
        var host = new StdinLeaseHost(4); var frame = new StdinByteFramer(4);
        var a = host.claim(READ).token(); require(host.request(a).status() == PENDING);
        var p = host.start().ticket(); require(frame.feed(input,0,1).status() == StdinByteFramer.Status.NEED_INPUT);
        host.revoke(); require(!host.quiescent());
        require(frame.feed(input,1,5).status() == StdinByteFramer.Status.RECORD);
        require(host.complete(p,frame.record(),false) == OK && frame.acknowledge());
        require(host.quiescent() && !host.accounting().staged());
        var bad = new StdinLeaseHost(4); var framer = new StdinByteFramer(4);
        var b = bad.claim(READ).token(); require(bad.request(b).status() == PENDING); p = bad.start().ticket();
        require(framer.feed(new byte[]{(byte)255,10},0,2).status() == StdinByteFramer.Status.RECORD);
        require(bad.complete(p,framer.record(),false) == OK && framer.acknowledge());
        require(bad.poll(b).status() == INVALID_RECORD);
        System.out.println("PASS " + cases + " split/cancel histories, revoke and malformed UTF-8");
    }
}

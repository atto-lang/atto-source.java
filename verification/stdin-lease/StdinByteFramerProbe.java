import dev.oreslang.runtime.StdinByteFramer;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.io.*;
import static dev.oreslang.runtime.StdinByteFramer.Status.*;

public class StdinByteFramerProbe {
    static void require(boolean v) { if (!v) throw new AssertionError(); }
    // Independent whole-input oracle: split on LF, trim one CR only at LF.
    static List<String> oracle(byte[] data, int limit) {
        List<String> out = new ArrayList<>(); int start = 0;
        for (int i = 0; i <= data.length; i++) {
            if (i < data.length && data[i] != 10) continue;
            if (i == data.length && i == start) break;
            int end = i;
            if (i < data.length && end > start && data[end-1] == 13) end--;
            if (end-start > limit) { out.add("quota"); return out; }
            out.add(HexFormat.of().formatHex(data, start, end)); start = i+1;
        }
        out.add("eof"); return out;
    }
    static List<String> run(byte[] data, int limit, int mask) {
        var f = new StdinByteFramer(limit); List<String> out = new ArrayList<>();
        int start = 0;
        for (int end = 1; end <= data.length; end++) {
            if (end < data.length && (mask & (1 << (end-1))) == 0) continue;
            while (start < end) {
                var s = f.feed(data,start,end-start);
                require(s.consumed() > 0 && s.consumed() <= end-start); start += s.consumed();
                if (s.status() == QUOTA) {
                    require(f.finish() == QUOTA && f.feed(data,0,0).status() == QUOTA);
                    out.add("quota"); return out;
                }
                if (s.status() == RECORD) {
                    require(f.hasRecord() && f.feed(data,start,end-start).status() == BUSY);
                    require(f.finish() == BUSY); out.add(HexFormat.of().formatHex(f.record()));
                    require(f.acknowledge() && !f.acknowledge() && f.record() == null);
                } else require(s.status() == NEED_INPUT);
            }
        }
        var end = f.finish();
        if (end == QUOTA) { out.add("quota"); require(f.finish() == QUOTA); return out; }
        if (end == RECORD) { out.add(HexFormat.of().formatHex(f.record())); require(f.acknowledge()); }
        else require(end == EOF);
        require(f.finish() == EOF && f.feed(data,0,0).status() == EOF);
        out.add("eof"); return out;
    }
    public static void main(String[] args) throws Exception {
        byte[] alphabet = {0,10,13,65,(byte)0xc2,(byte)0xa2,(byte)0xff};
        int cases=0;
        for (int n=0, words=1; n<=4; n++,words*=alphabet.length) {
            for (int w=0; w<words; w++) {
                byte[] b=new byte[n]; int v=w;
                for(int i=0;i<n;i++){ b[i]=alphabet[v%alphabet.length]; v/=alphabet.length; }
                for(int limit=1;limit<=3;limit++) for(int mask=0;mask<(1<<Math.max(0,n-1));mask++) {
                    require(oracle(b,limit).equals(run(b,limit,mask))); cases++;
                }
            }
        }
        byte[] max = new byte[65538]; Arrays.fill(max,(byte)65); max[65536]=13; max[65537]=10;
        var f = new StdinByteFramer(65536); require(f.feed(max,0,max.length).status()==RECORD);
        require(f.record().length==65536); require(f.acknowledge() && f.finish()==EOF);
        // Actual subprocess pipe; caller retains each unread chunk tail.
        var child = new ProcessBuilder("sh","-c","printf 'a\\r\\n\\nlast'").start();
        byte[] data = child.getInputStream().readAllBytes(); require(child.waitFor()==0);
        require(run(data,8,127).equals(List.of("61","","6c617374","eof")));
        System.out.println("PASS Java byte framing: "+cases+" exhaustive comparisons, max boundary, OS pipe");
    }
}

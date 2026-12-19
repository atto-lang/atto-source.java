package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.ArrayList;
import static dev.oreslang.runtime.StdinByteFramer.Status.*;

public final class StdinByteFramerOwnershipProbe {
    private static void require(boolean ok) { if (!ok) throw new AssertionError("framer ownership"); }
    private static String hex(byte[] data) { return HexFormat.of().formatHex(data); }
    private static void reject(Runnable call) {
        try { call.run(); } catch (IndexOutOfBoundsException expected) { return; }
        throw new AssertionError("invalid input range accepted");
    }
    private static void ownership() {
        var f = new StdinByteFramer(4);
        byte[] input = {99,65,66,99};
        require(f.feed(input,1,2).status()==NEED_INPUT);
        Arrays.fill(input,(byte)0);
        reject(()->f.feed(input,-1,1)); reject(()->f.feed(input,1,-1));
        reject(()->f.feed(input,3,2)); reject(()->f.feed(input,Integer.MAX_VALUE,1));
        require(f.feed(new byte[]{13,10,99},0,3).equals(new StdinByteFramer.Step(RECORD,2)));
        byte[] record=f.record(); require(hex(record).equals("4142"));
        Arrays.fill(record,(byte)0); require(hex(f.record()).equals("4142"));
        require(f.acknowledge() && f.record()==null && !f.acknowledge());
        require(f.feed(new byte[]{10},0,1).status()==RECORD && f.record().length==0);
        require(f.acknowledge() && f.finish()==EOF);
        reject(()->f.feed(input,4,1)); require(f.finish()==EOF);
    }
    private static void pipe() throws java.io.IOException {
        var f=new StdinByteFramer(8);List<String> records=new ArrayList<>();byte[] b=new byte[2];int n;
        while((n=System.in.read(b))!=-1) {
            int at=0;
            while(at<n) {
                var step=f.feed(b,at,n-at);require(step.consumed()>0&&step.consumed()<=n-at);at+=step.consumed();
                if(step.status()==RECORD) { records.add(hex(f.record()));require(f.acknowledge()); }
                else require(step.status()==NEED_INPUT);
            }
        }
        var end=f.finish();if(end==RECORD){records.add(hex(f.record()));require(f.acknowledge());end=f.finish();}
        require(end==EOF&&records.equals(List.of("f09f9880","","780d")));
    }
    public static void main(String[] args) throws java.io.IOException {
        if(args.length==1) { pipe();System.out.println("PASS split Unicode OS pipe and final CR"); }
        else { ownership();System.out.println("PASS defensive copies and checked ranges"); }
    }
}

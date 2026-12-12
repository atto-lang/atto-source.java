package dev.oreslang.compiler;

import java.util.*;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import static dev.oreslang.compiler.CbcOwnershipMirV1.*;
import static dev.oreslang.compiler.CbcCheckedExitMirV1.*;

/** Shared two-node finite domain, matching atto-source.js checked-exit parity probe. */
final class CbcCheckedExitParityProbe {
    private static final List<Symbol> SYMS=List.of(new Symbol("r",Type.RESOURCE));
    private static final Instruction A=new Instruction(Op.ACQUIRE,"r"), U=new Instruction(Op.USE,"r"), D=new Instruction(Op.CONSUME,"r");
    private static final List<List<Instruction>> OPS=List.of(List.of(),List.of(A),List.of(U),List.of(D),List.of(A,D));
    public static void main(String[] args) throws Exception {
        var bits=new StringBuilder(28000);int admitted=0;
        for(Channel c:Channel.values())for(var a:OPS)for(var b:OPS)for(Event e:Event.values())for(Exit x:Exit.values())for(int back=-1;back<Event.values().length;back++) {
            var nodes=List.of(new Node("a",Channel.NORMAL,a,List.of(new Edge("b",e)),Exit.NONE),
                new Node("b",c,b,back<0?List.of():List.of(new Edge("a",Event.values()[back])),x));
            boolean ok;
            try{CbcCheckedExitMirV1.validate(SYMS,nodes,"a");ok=true;}catch(IllegalArgumentException rejected){ok=false;}
            bits.append(ok?'1':'0');if(ok)admitted++;
        }
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bits.toString().getBytes(StandardCharsets.US_ASCII)));
        if(bits.length()!=28000||admitted!=30||!digest.equals("bbccbe9e546e3763d12db3064fc85172f0bdab75168f6167ebfc91ff51a162b0"))throw new AssertionError("unexpected finite-domain result");
        System.out.println("CBC_CHECKED_EXIT_PARITY "+bits.length()+" "+admitted+" "+digest);
        if(args.length==1&&args[0].equals("--bits"))System.out.println(bits);
    }
}

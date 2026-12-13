package dev.oreslang.runtime.persistence;

import java.util.List;
import java.nio.charset.StandardCharsets;

public final class CommandReplayProofTestMain {
    private CommandReplayProofTestMain() {}
    private static void expect(String expected, String actual) {
        if (!expected.equals(actual)) throw new AssertionError(actual);
    }
    public static void main(String[] args) {
        byte[] binary={0,1,2,(byte)255};
        expect("e0cf9ed3dcfaccfc9eab3f84b67c1ca3bf4e4fcca8c23da1bd3d311763535906",CommandReplayProof.eventsDigest(1,List.of(binary)));
        expect("12ec76ae5f85c0fa02c856daa01e7d8ff7e46c217b1016862cdced2a00385c04",CommandReplayProof.eventsDigest(1,List.of(binary,new byte[0],"😀".getBytes(StandardCharsets.UTF_8))));
        expect("79267bc639aa66868083c5a9cc5d93a434d2ff510369e4cc1a1518af640596e7",CommandReplayProof.eventsDigest(2,List.of(binary)));
        if (CommandReplayProof.eventsDigest(1,List.of(binary,new byte[0])).equals(CommandReplayProof.eventsDigest(1,List.of(new byte[0],binary)))) throw new AssertionError("order not bound");
        try {CommandReplayProof.eventsDigest(1,List.of(new byte[1048577]));throw new AssertionError("size not bound");} catch (IllegalArgumentException expected) { }
        System.out.println("PASS 5 Java/Node command-digest vectors and controls");
    }
}

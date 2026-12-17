import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/** Independent host witness; no actor runtime, guest execution or storage proof. */
public final class DurableJournalV2Parity {
    private static MessageDigest hash(String domain) throws Exception {
        var h = MessageDigest.getInstance("SHA-256"); field(h, domain); return h;
    }
    private static void number(MessageDigest h, long n) {
        if (n < 0) throw new IllegalArgumentException("negative number");
        h.update(ByteBuffer.allocate(8).putLong(n).array());
    }
    private static void field(MessageDigest h, byte[] b) { number(h, b.length); h.update(b); }
    private static void field(MessageDigest h, String s) { field(h, s.getBytes(StandardCharsets.US_ASCII)); }
    private static void scope(MessageDigest h, String tenant, String timeline) {
        if (!tenant.matches("[A-Za-z0-9_.-]{1,128}") || !timeline.matches("[A-Za-z0-9_.-]{1,128}"))
            throw new IllegalArgumentException("invalid scope");
        field(h, tenant); field(h, "a"); field(h, "s"); field(h, timeline);
    }
    private static byte[] genesis(String tenant, String timeline) throws Exception {
        var h = hash("atto.durable.journal.genesis.v2"); scope(h, tenant, timeline); return h.digest();
    }
    private static byte[] event(byte[] prior, long version, long schema, byte[] payload) throws Exception {
        if (prior.length != 32 || version <= 0 || schema <= 0 || schema > 0xffffffffL || payload.length > 65536)
            throw new IllegalArgumentException("invalid event");
        var h = hash("atto.durable.journal.event.v2"); h.update(prior); number(h, version); number(h, schema); field(h, payload); return h.digest();
    }
    private static byte[] snapshot(String tenant, String timeline, long version, long schema, byte[] anchor, byte[] state) throws Exception {
        if (version <= 0 || schema <= 0 || schema > 0xffffffffL || anchor.length != 32 || state.length > 1048576)
            throw new IllegalArgumentException("invalid snapshot");
        var h = hash("atto.durable.snapshot.v2"); scope(h, tenant, timeline); number(h, version); number(h, schema); h.update(anchor); field(h, state); return h.digest();
    }
    private static int checks;
    private static void require(boolean ok) { if (!ok) throw new AssertionError("journal parity"); checks++; }
    @FunctionalInterface private interface Attempt { void run() throws Exception; }
    private static void rejects(Attempt attempt) throws Exception {
        try { attempt.run(); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError("expected invalid input");
    }
    public static void main(String[] args) throws Exception {
        byte[] g = genesis("t", "line");
        byte[] a = event(g, 1, 7, new byte[]{97,98,99});
        byte[] b = event(a, 2, 8, new byte[0]);
        byte[] c = event(b, 3, 9, new byte[]{(byte)0xaa});
        var hex = HexFormat.of();
        require(hex.formatHex(c).equals("e32f80ece7c131cfcad78001d6fc139d2228c38849dc20c19636e97b6e089a18"));
        require(hex.formatHex(snapshot("t", "line", 3, 1, c, new byte[]{0,(byte)255})).equals("a55eae846776bc9799fa7460aaa98af7b3c09bd62bb47244df70ef9268fefe02"));
        require(!Arrays.equals(g, genesis("u", "line")));
        require(!Arrays.equals(g, genesis("t", "other")));
        require(!Arrays.equals(c, event(b, 3, 9, new byte[]{(byte)0xbb})));
        require(!Arrays.equals(c, event(b, 3, 8, new byte[]{(byte)0xaa})));
        require(!Arrays.equals(c, event(b, 4, 9, new byte[]{(byte)0xaa})));
        require(hex.formatHex(event(g, 9007199254740992L, 1, new byte[0])).equals("343ba54007823101f33f4033c966f846d1b2bc4c56dad386cf2a71620fb04024"));
        require(hex.formatHex(event(g, 9007199254740993L, 1, new byte[0])).equals("f7210034d9e22ffe733da7818523cc4966a6d3e528d9453b8f3ad4463ad60f4d"));
        require(hex.formatHex(event(g, Long.MAX_VALUE, 0xffffffffL, new byte[0])).equals("f3d59f61919b4be12b2cc57502f0d8cf884871a188c64aaf546075011aad60f3"));
        rejects(() -> event(g, 0, 1, new byte[0]));
        rejects(() -> event(g, Long.MIN_VALUE, 1, new byte[0]));
        rejects(() -> event(g, 1, 0, new byte[0]));
        rejects(() -> event(g, 1, 0x100000000L, new byte[0]));
        rejects(() -> event(g, 1, 1, new byte[65537]));
        rejects(() -> event(new byte[31], 1, 1, new byte[0]));
        rejects(() -> snapshot("t", "line", 1, 1, g, new byte[1048577]));
        rejects(() -> genesis("bad key", "line"));
        rejects(() -> genesis("t", ""));
        rejects(() -> genesis("\u00e9", "line"));
        byte[] prefix = g;
        for (int n = 1; n <= 1024; n++) {
            byte[] payload = ByteBuffer.allocate(4).putInt(n).array();
            byte[] next = event(prefix, n, 1, payload);
            require(!Arrays.equals(prefix, next)); prefix = next;
        }
        System.out.println("JOURNAL_V2_PARITY|checks=" + checks + "|chain=" + hex.formatHex(prefix) + "|guest_atto=0");
    }
}

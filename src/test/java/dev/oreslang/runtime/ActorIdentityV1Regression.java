package dev.oreslang.runtime;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import static dev.oreslang.runtime.ActorIdentityV1.*;

public final class ActorIdentityV1Regression {
    private static final HexFormat HEX = HexFormat.of();
    private static final String PREFIX = "4f41494401000874656e616e742d610008636f6d6d65726365000d73686f7070696e675f63617274";
    private static Identity id(Key key) { return new Identity("tenant-a", "commerce", "shopping_cart", key); }
    private static void check(boolean ok) { if (!ok) throw new AssertionError("OAID mismatch"); }
    private static void reject(Runnable op) {
        try { op.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid OAID accepted");
    }
    private static void golden(Key key, String suffix, String hash) {
        Identity value = id(key);
        byte[] bytes = encode(value);
        check(HEX.formatHex(bytes).equals(PREFIX + suffix));
        check(HEX.formatHex(digest(value)).equals(hash));
        check(decode(bytes).equals(value));
    }
    public static void main(String[] args) {
        golden(new Text("customer-42"), "01000b637573746f6d65722d3432", "b2dbb6759eda51e096106dd0a0c9b87b29ba03d9df9008650152674bdd5f3498");
        golden(new Text("42"), "0100023432", "1a4e6991224f7939e602c91c0113550acedf6bb441a1209171cf3a7343da458e");
        golden(new Unsigned(42), "03000000000000002a", "3588df01b187f32728f05d87036dc448ff243fd17b5c9594637c67e25fd5c964");
        golden(new Signed(42), "04000000000000002a", "5db6a92294e8f188daaae2f0b055b893036d70071bdc6ffdb15fcde8e55bfbe5");
        golden(new Unsigned(-1), "03ffffffffffffffff", "ebb534b26c900b0bddb9f4df0b25588c91eb622eeb0159ec44818a9bf03e6699");
        golden(new Signed(Long.MIN_VALUE), "048000000000000000", "d1183e38e75d7e80bc9bc06f5f4eda88cfafbcdec52ff6da2838557428da6ef2");
        golden(new Uuid(UUID.fromString("018f1234-5678-7abc-8def-0123456789ab")), "02018f123456787abc8def0123456789ab", "ea414da43c09a49b26b08175733defaed92f14260d5f8c01bdf231a63716b890");
        golden(new Compound(List.of(new Text("\u00e9"), new Unsigned(42), new Signed(-1))), "0503010002c3a903000000000000002a04ffffffffffffffff", "5c74527f74cd1c57bab1edffb2f93657f65592f313a44fda02ccf96fe275e927");
        golden(new Text("\ufeffx"), "010004efbbbf78", "fb9960999dcf996d1bba02d7a397f2daf5c27ec7e40a6fcda2c41ffe4124b8b2");
        golden(new Text("\ud83d\ude00"), "010004f09f9880", "a21ee2e9d7b9b1326c344ced8c71f16f88adacd8aefcefdc4b2a97b27ff409b4");
        int rejected = 0;
        for (String text : new String[]{"", "e\u0301", "\ud800", "\udc00", "x\u0000", "\u007f", "a".repeat(257), "\u00e9".repeat(129)}) {
            reject(() -> encode(id(new Text(text)))); rejected++;
        }
        reject(() -> encode(id(new Compound(List.of(new Compound(List.of(new Text("a"), new Text("b"))), new Text("c")))))); rejected++;
        reject(() -> encode(id(new Compound(java.util.Collections.nCopies(8, new Text("a".repeat(256))))))); rejected++;
        byte[] valid = encode(id(new Text("customer-42")));
        for (int n = 0; n < valid.length; n++) {
            byte[] truncated = Arrays.copyOf(valid, n);
            reject(() -> decode(truncated)); rejected++;
        }
        reject(() -> decode(Arrays.copyOf(valid, valid.length + 1))); rejected++;
        byte[] version = valid.clone(); version[4] = 2;
        reject(() -> decode(version)); rejected++;
        reject(() -> decode(HEX.parseHex(PREFIX + "010001ff"))); rejected++;
        reject(() -> decode(HEX.parseHex(PREFIX + "01000365cc81"))); rejected++;
        reject(() -> decode(HEX.parseHex(PREFIX + "ff"))); rejected++;
        reject(() -> decode(new byte[1025])); rejected++;
        Random random = new Random(0x4f414944L);
        for (int i = 0; i < 10000; i++) {
            long x = random.nextLong(), y = random.nextLong();
            Key key = switch (i % 5) {
                case 0 -> new Text("key-" + Long.toUnsignedString(x));
                case 1 -> new Uuid(new UUID(x, y));
                case 2 -> new Unsigned(x);
                case 3 -> new Signed(x);
                default -> new Compound(List.of(new Text("\ufeff" + i), new Signed(x), new Unsigned(y)));
            };
            Identity value = id(key);
            byte[] bytes = encode(value);
            check(decode(bytes).equals(value));
            check(Arrays.equals(bytes, encode(decode(bytes))));
            check(!Arrays.equals(encode(id(new Signed(x))), encode(id(new Unsigned(x)))));
        }
        System.out.println("OAID Java: 10 byte/hash goldens, 10000 generated roundtrips, " + rejected + " negative cases");
    }
}

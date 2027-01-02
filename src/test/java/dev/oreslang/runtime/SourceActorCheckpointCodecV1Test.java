package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class SourceActorCheckpointCodecV1Test {
    private static List<SourceActorCheckpointCodecV1.Field> fields() {
        return List.of(
                new SourceActorCheckpointCodecV1.Field("count", "int"),
                new SourceActorCheckpointCodecV1.Field("ready", "bool"),
                new SourceActorCheckpointCodecV1.Field("name", "string"));
    }

    @Test
    void roundTripIsDeterministicAndSchemaSensitive() {
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        values.put("count", 42L);
        values.put("ready", true);
        values.put("name", "worker-π");

        byte[] first = SourceActorCheckpointCodecV1.encode(fields(), values);
        byte[] second = SourceActorCheckpointCodecV1.encode(fields(), values);
        assertArrayEquals(first, second);
        assertEquals(values, SourceActorCheckpointCodecV1.decode(fields(), first));

        String base = SourceActorCheckpointCodecV1.schemaSha256("Counter", fields());
        String differentOrder = SourceActorCheckpointCodecV1.schemaSha256(
                "Counter",
                List.of(fields().get(1), fields().get(0), fields().get(2)));
        String differentType = SourceActorCheckpointCodecV1.schemaSha256(
                "Counter",
                List.of(
                        new SourceActorCheckpointCodecV1.Field("count", "string"),
                        fields().get(1),
                        fields().get(2)));
        assertNotEquals(base, differentOrder);
        assertNotEquals(base, differentType);
    }

    @Test
    void rejectsFieldTamperTrailingBytesWrongTagAndOversize() {
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        values.put("count", 42L);
        values.put("ready", false);
        values.put("name", "worker");
        byte[] good = SourceActorCheckpointCodecV1.encode(fields(), values);

        byte[] badName = good.clone();
        // First field starts after magic(8)+count(4)+nameLen(2).
        badName[14] ^= 1;
        assertThrows(SecurityException.class,
                () -> SourceActorCheckpointCodecV1.decode(fields(), badName));

        byte[] badTag = good.clone();
        // "count" is 5 UTF-8 bytes; first tag follows 8+4+2+5.
        badTag[19] = 99;
        assertThrows(SecurityException.class,
                () -> SourceActorCheckpointCodecV1.decode(fields(), badTag));

        byte[] extra = java.util.Arrays.copyOf(good, good.length + 1);
        assertThrows(SecurityException.class,
                () -> SourceActorCheckpointCodecV1.decode(fields(), extra));

        LinkedHashMap<String, Object> huge = new LinkedHashMap<>(values);
        huge.put("name", "x".repeat(1_048_576));
        assertThrows(IllegalArgumentException.class,
                () -> SourceActorCheckpointCodecV1.encode(fields(), huge));
    }

    @Test
    void rejectsUnsupportedRuntimeShapeInsteadOfSerializingJvmIdentity() {
        assertThrows(IllegalArgumentException.class,
                () -> new SourceActorCheckpointCodecV1.Field("ref", "ActorRef"));
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        values.put("count", new Object());
        values.put("ready", true);
        values.put("name", "x");
        assertThrows(SecurityException.class,
                () -> SourceActorCheckpointCodecV1.encode(fields(), values));

        LinkedHashMap<String, Object> hidden = new LinkedHashMap<>();
        hidden.put("count", 1L);
        hidden.put("ready", true);
        hidden.put("name", "ok");
        hidden.put("hiddenJvmHandle", new Object());
        assertThrows(SecurityException.class,
                () -> SourceActorCheckpointCodecV1.encode(fields(), hidden));

        LinkedHashMap<String, Object> floating = new LinkedHashMap<>();
        floating.put("count", 42.5d);
        floating.put("ready", true);
        floating.put("name", "no-coercion");
        assertThrows(SecurityException.class,
                () -> SourceActorCheckpointCodecV1.encode(fields(), floating));

        LinkedHashMap<String, Object> tooWide = new LinkedHashMap<>();
        tooWide.put("count", java.math.BigInteger.valueOf(Long.MAX_VALUE).add(java.math.BigInteger.ONE));
        tooWide.put("ready", true);
        tooWide.put("name", "overflow");
        assertThrows(SecurityException.class,
                () -> SourceActorCheckpointCodecV1.encode(fields(), tooWide));
    }

    /** Bytes never give access to an actor: only the upgrade that wrote a reference can read it. */
    @Test
    void referencesAreNotReadOrWrittenOutsideALiveUpgrade() {
        var field = List.of(new SourceActorCheckpointCodecV1.Field("log", "ActorRef<Log>"));
        LinkedHashMap<String, Object> none = new LinkedHashMap<>();
        none.put("log", null);
        var refused = assertThrows(IllegalArgumentException.class, () -> SourceActorCheckpointCodecV1.encode(field, none));
        assertTrue(refused.getMessage().contains("cannot be stored or moved"), refused::getMessage);

        // A forged checkpoint that names position 0: the same bytes as an int field with another tag.
        LinkedHashMap<String, Object> number = new LinkedHashMap<>();
        number.put("log", 0L);
        byte[] asInt = SourceActorCheckpointCodecV1.encode(
                List.of(new SourceActorCheckpointCodecV1.Field("log", "int")), number);
        byte[] forged = java.util.Arrays.copyOf(asInt, asInt.length - 4);
        forged[forged.length - 5] = 5;
        refusedRead(field, forged, "outside a live upgrade");
        refusedRead(field, asInt, "tag/size mismatch");
    }

    private static void refusedRead(List<SourceActorCheckpointCodecV1.Field> fields, byte[] bytes, String why) {
        var refused = assertThrows(SecurityException.class, () -> SourceActorCheckpointCodecV1.decode(fields, bytes));
        assertTrue(refused.getMessage().contains(why), refused::getMessage);
    }

    @Test
    void preservesSignedInt64ExtremesAndUnicodeExactly() {
        for (long value : new long[]{Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE}) {
            LinkedHashMap<String, Object> values = new LinkedHashMap<>();
            values.put("count", value);
            values.put("ready", value >= 0);
            values.put("name", "µ-🙂-" + value);
            byte[] encoded = SourceActorCheckpointCodecV1.encode(fields(), values);
            assertEquals(values, SourceActorCheckpointCodecV1.decode(fields(), encoded));
        }
    }

    /** Every cut and every changed byte either still names fields or is refused. */
    @Test
    void readsTheFieldsOfACheckpointAndSurvivesDamage() {
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        values.put("count", 42L);
        values.put("ready", true);
        values.put("name", "atto");
        byte[] bytes = SourceActorCheckpointCodecV1.encode(fields(), values);
        assertEquals(fields(), SourceActorCheckpointCodecV1.fields(bytes));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), () -> {
            for (int i = 0; i < bytes.length; i++) {
                byte[] cut = java.util.Arrays.copyOf(bytes, i);
                try { SourceActorCheckpointCodecV1.fields(cut); } catch (IllegalArgumentException | SecurityException refused) { }
                for (int bit = 0; bit < 8; bit++) {
                    byte[] changed = bytes.clone();
                    changed[i] ^= (byte) (1 << bit);
                    try { SourceActorCheckpointCodecV1.fields(changed); } catch (IllegalArgumentException | SecurityException refused) { }
                }
            }
        });
        byte[] backwards = bytes.clone();
        // The string's length, then its four bytes, end the checkpoint.
        java.nio.ByteBuffer.wrap(backwards).putInt(bytes.length - 8, -11);
        assertThrows(IllegalArgumentException.class, () -> SourceActorCheckpointCodecV1.fields(backwards));
    }

    private static SourceActorCheckpointCodecV1.Field of(String name, String type) { return new SourceActorCheckpointCodecV1.Field(name, type); }

    /** The bytes that LLVM and .NET write for the same state (saved_actor_v1_test.cpp). */
    @Test
    void arraysHaveTheBytesOfTheOtherCompilers() {
        var none = new SourceActorCheckpointCodecV1.Case(1, false, List.of());
        var foot = new SourceActorCheckpointCodecV1.Case(2, false, List.of());
        var cases = new LinkedHashMap<String, SourceActorCheckpointCodecV1.Case>();
        cases.put("Meter", none);
        cases.put("Foot", foot);
        var unit = new SourceActorCheckpointCodecV1.EnumShape("unit", "Unit", cases, parts -> parts);
        var meter = new NominalEnumValue("unit", "Unit", "Meter", 1, null);
        var feet = new NominalEnumValue("unit", "Unit", "Foot", 2, null);
        var shelf = List.of(
                SourceActorCheckpointCodecV1.Field.array("sizes", of("element", "int")),
                SourceActorCheckpointCodecV1.Field.array("flags", of("element", "bool")),
                SourceActorCheckpointCodecV1.Field.array("units", new SourceActorCheckpointCodecV1.Field("element", unit)),
                SourceActorCheckpointCodecV1.Field.inverted("rows", "Row",
                        List.of(of("n", "int"), of("even", "bool"), new SourceActorCheckpointCodecV1.Field("unit", unit))));
        known(shelf, java.util.Map.of("sizes", List.of(0L, 10L), "flags", List.of(false, true), "units", List.of(meter, feet),
                        "rows", java.util.Map.of("n", List.of(10L, -1L), "even", List.of(false, true), "unit", List.of(feet, feet))),
                "4154544F4153303100000004000573697A65730601000000020000000000000000000000000000000A0005666C61677306020000000200010005756E"
                + "697473060400000002000200054D657465720004466F6F74000000010004726F777307000300046576656E0200000002000100016E01000000020000"
                + "00000000000AFFFFFFFFFFFFFFFF0004756E69740400000002000200054D657465720004466F6F7400010001");
        var notes = List.of(of("total", "double"), SourceActorCheckpointCodecV1.Field.array("words", of("element", "string")),
                SourceActorCheckpointCodecV1.Field.array("sums", of("element", "double")));
        var values = java.util.Map.<String, Object>of("total", 0.1, "words", List.of("\u00e9", ""), "sums", List.of(-0.0, 0.1));
        known(notes, values, "4154544F41533031000000030005746F74616C083FB999999999999A0005776F72647306030000000200000002C3A900000000"
                + "000473756D7306080000000280000000000000003FB999999999999A");
        byte[] bytes = SourceActorCheckpointCodecV1.encode(notes, values);
        assertEquals(List.of("double", "Array", "Array"), SourceActorCheckpointCodecV1.fields(bytes).stream()
                .map(SourceActorCheckpointCodecV1.Field::type).toList());
        for (int length = 0; length < bytes.length; length++) {
            byte[] cut = java.util.Arrays.copyOf(bytes, length);
            assertThrows(RuntimeException.class, () -> SourceActorCheckpointCodecV1.decode(notes, cut));
        }
        var empty = List.of(shelf.get(3));
        known(empty, java.util.Map.of("rows", shelf.get(3).empty()), null);
    }

    private static void known(List<SourceActorCheckpointCodecV1.Field> fields, java.util.Map<String, Object> values, String hex) {
        byte[] bytes = SourceActorCheckpointCodecV1.encode(fields, values);
        if (hex != null) assertEquals(hex, java.util.HexFormat.of().withUpperCase().formatHex(bytes));
        assertEquals(values, SourceActorCheckpointCodecV1.decode(fields, bytes));
    }
}

package dev.oreslang.runtime;

import org.junit.jupiter.api.Test;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

final class RequiredMapSchemaStorageTest {
    private static void validate(Object key, Object value) {
        boolean ok = switch ((String) key) {
            case "foo" -> value instanceof Integer;
            case "bar" -> value instanceof Boolean;
            default -> value instanceof String;
        };
        if (!ok) throw new IllegalArgumentException("schema type mismatch");
    }

    @Test void constructionRequiresEveryDeclaredRequiredKey() {
        assertThrows(IllegalArgumentException.class, () ->
                OresKeyedMap.schemaStringKeys(RequiredMapSchemaStorageTest::validate,
                        Set.of("foo"), Map.of("bar", true)));
        assertThrows(IllegalArgumentException.class, () ->
                OresKeyedMap.schemaStringKeys(RequiredMapSchemaStorageTest::validate,
                        Set.of("foo"), Map.of("foo", true)));
    }

    @Test void everyDeletionPathPreservesPresenceAndMetadataIsDetached() {
        Set<String> required = new HashSet<>(Set.of("foo"));
        OresKeyedMap<String, Object> map = OresKeyedMap.schemaStringKeys(
                RequiredMapSchemaStorageTest::validate, required,
                Map.of("foo", 5, "bar", true, "extra", "Lima"));
        required.clear();
        var before = map.shallowSnapshot();
        assertThrows(IllegalArgumentException.class, () -> map.take("foo"));
        assertThrows(IllegalArgumentException.class, () -> map.remove("foo"));
        assertThrows(IllegalArgumentException.class, map::clear);
        assertEquals(before, map.shallowSnapshot());
        assertEquals(true, map.take("bar").value());
        assertEquals("Lima", map.remove("extra"));
        assertEquals(5, map.put("foo", 9));
        assertEquals(9, map.getRequired("foo"));
    }

    @Test void wrongKnownAndRestWritesAndLateBatchFailureAreAtomic() {
        OresKeyedMap<String, Object> map = OresKeyedMap.schemaStringKeys(
                RequiredMapSchemaStorageTest::validate, Set.of("foo"), Map.of("foo", 5));
        assertThrows(IllegalArgumentException.class, () -> map.put("foo", "wrong"));
        assertThrows(IllegalArgumentException.class, () -> map.put("extra", 5));
        var batch = new LinkedHashMap<String, Object>();
        batch.put("foo", 10);
        batch.put("extra", false);
        assertThrows(IllegalArgumentException.class, () -> map.putAll(batch));
        assertEquals(Map.of("foo", 5), map.shallowSnapshot());
        assertThrows(UnsupportedOperationException.class, () -> map.shallowSnapshot().clear());
    }

    @Test void noRequiredKeysPreservesOrdinaryClear() {
        OresKeyedMap<String, Object> map = OresKeyedMap.schemaStringKeys(
                RequiredMapSchemaStorageTest::validate, Set.of(), Map.of("extra", "yes"));
        map.clear();
        assertTrue(map.isEmpty());
    }
}

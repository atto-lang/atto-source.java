package dev.oreslang.runtime;

import dev.oreslang.ast.Ast;
import java.util.LinkedHashMap;
import java.util.Map;

/** Private, bounded copies carried by the same charged snapshot as startup.
 * The period in a wire key cannot occur in an init identifier. */
public final class ActorConfig {
    private ActorConfig() {}

    public static void encode(Ast.ActorMessageContract schema, Map<String, Long> out,
                              String key, Object value) {
        String type = schema.config().get(key.substring(7));
        if (type == null) throw new IllegalArgumentException("E_CONFIG_UNKNOWN: " + key);
        if (out.containsKey(key)) throw new IllegalArgumentException("E_SPAWN_OPTION_DUPLICATE: " + key);
        if (type.equals("int") && (value instanceof Long || value instanceof Integer))
            out.put(key, ((Number) value).longValue());
        else if (type.equals("bool") && value instanceof Boolean b)
            out.put(key, b ? 1L : 0L);
        else if (type.equals("String") && value instanceof String text) {
            // Preserve UTF-16 code units including embedded zeros.
            if (text.length() > 1020 || 1 + (text.length() + 3) / 4 > 256 - out.size())
                throw new IllegalArgumentException("E_SPAWN_OPTION_LIMIT: config text");
            out.put(key, (long) text.length());
            for (int i = 0; i < text.length(); i += 4) {
                long word = 0;
                for (int j = 0; j < 4 && i + j < text.length(); j++)
                    word |= (long) text.charAt(i + j) << (16 * j);
                out.put(key + "." + i, word);
            }
        } else throw new IllegalArgumentException("E_CONFIG_TYPE: " + key);
    }

    public static Map<String, Object> decode(Ast.ActorMessageContract schema, Map<String, Long> inputs) {
        if (inputs.size() > 256 || !inputs.keySet().containsAll(schema.initInts()))
            throw new IllegalArgumentException("E_INIT_SCHEMA: invalid startup fields");
        var values = new LinkedHashMap<String, Object>();
        int words = schema.initInts().size();
        for (var item : schema.config().entrySet()) {
            String key = "config." + item.getKey();
            Long n = inputs.get(key);
            if (n == null) throw new IllegalArgumentException("E_CONFIG_MISSING: " + key);
            words++;
            Object value;
            if (item.getValue().equals("int")) value = n;
            else if (item.getValue().equals("bool") && (n == 0 || n == 1)) value = n == 1;
            else if (item.getValue().equals("String") && n >= 0 && n <= 1020) {
                StringBuilder text = new StringBuilder(n.intValue());
                for (int i = 0; i < n; i += 4) {
                    Long word = inputs.get(key + "." + i);
                    if (word == null) throw new IllegalArgumentException("E_CONFIG_MISSING: " + key);
                    words++;
                    for (int j = 0; j < 4 && i + j < n; j++)
                        text.append((char) (word >>> (16 * j)));
                }
                value = text.toString();
            } else throw new IllegalArgumentException("E_CONFIG_TYPE: " + key);
            values.put(item.getKey(), value);
        }
        if (words != inputs.size()) throw new IllegalArgumentException("E_INIT_SCHEMA: unexpected startup field");
        return values;
    }
}

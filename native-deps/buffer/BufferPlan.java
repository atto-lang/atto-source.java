package atto.buffer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;

/** Closed one-call IR shared by the direct compiler and the Truffle frontend.
 * There is no executable path, host capability or raw syntax in a plan. */
public record BufferPlan(String module, String symbol, String digest) {
    private static final String ID = "[a-z_][a-z_0-9]{0,62}";
    private static final Set<String> RESERVED = Set.of("unsafe","susp","mut","suspends","main","int","pub",
        "fnc","import","from","return","const","let","val");
    private static final Pattern TOKEN = Pattern.compile(
        "[a-zA-Z_][a-zA-Z_0-9]*|\"native:" + ID + "\"|[.;:(){}]");
    private static final Pattern SPACE = Pattern.compile("[ \\r\\n\\t]*+");
    private static final int LIMIT = 65536;

    public BufferPlan {
        if (!module.matches(ID) || !symbol.matches(ID) || RESERVED.contains(symbol) || symbol.equals("try_publish")
                || !digest.matches("[0-9a-f]{64}")) throw denied();
    }

    private static IllegalArgumentException denied() {
        return new IllegalArgumentException("E_NATIVE_DENIED");
    }

    // Build arguments belong to the host. Reject the profile before opening source.
    public static BufferPlan lower(String[] args) throws IOException {
        if (args.length != 5 || !"regular".equals(args[0])) throw denied();
        var plan = new BufferPlan(args[1], args[2], args[3]);
        var path = Path.of(args[4]);
        if (!path.isAbsolute() || !args[4].endsWith(".atto")
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw denied();
        byte[] raw;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            raw = input.readNBytes(LIMIT + 1);
        }
        if (raw.length > LIMIT) throw denied();
        var p = new Parser(new String(raw, StandardCharsets.US_ASCII));
        p.take("import");
        var alias = p.name();
        p.take("from", "\"native:" + plan.module + "\"", ";", "pub", "fnc", "main", "(", "Bytes");
        var input = p.name();
        if (input.equals(alias)) throw denied();
        p.take(")", ":", "Bytes", "{", "return", alias, ".", plan.symbol, "(", input, ")", ";", "}");
        if (!p.next().isEmpty()) throw denied();
        return plan;
    }

    private static final class Parser {
        private final String text;
        private int offset;
        Parser(String text) { this.text = text; }

        String next() {
            var space = SPACE.matcher(text).region(offset, text.length());
            if (!space.lookingAt()) throw denied();
            offset = space.end();
            if (offset == text.length()) return "";
            var token = TOKEN.matcher(text).region(offset, text.length());
            if (!token.lookingAt()) throw denied();
            offset = token.end();
            return token.group();
        }

        String name() {
            var id = next();
            if (!id.matches(ID) || RESERVED.contains(id)) throw denied();
            return id;
        }

        void take(String... expected) {
            for (String s : expected) if (!s.equals(next())) throw denied();
        }
    }
}

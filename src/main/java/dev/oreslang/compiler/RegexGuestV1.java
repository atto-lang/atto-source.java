package dev.oreslang.compiler;

import dev.oreslang.parser.Lexer;
import dev.oreslang.parser.Token;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.io.IOException;
import java.util.*;
import static dev.oreslang.compiler.RegexAutomatonV1.*;
import static dev.oreslang.parser.Token.Type.*;

/** Checked, closed source-to-Java compilation for the regex Pattern profile. */
public final class RegexGuestV1 {
    private record Descriptor(Expr regex, Long number) {}
    private record Projection(int arity, int slot) {}
    private final Map<String,Expr> regex = new HashMap<>();
    private final Map<String,List<Descriptor>> patterns = new HashMap<>();
    private final Set<String> arrays = new HashSet<>();
    private final Set<String> names = new HashSet<>();
    private final Map<String,Projection> functions = new HashMap<>();
    private final List<Token> tokens;
    private int at;

    private RegexGuestV1(String source) {
        require(source.length() <= 65536 && source.getBytes(StandardCharsets.UTF_8).length <= 65536, LIMIT);
        tokens = new Lexer(source).scanRegexGuest();
        require(tokens.size() <= 32769, LIMIT);
    }
    private Token peek() { return tokens.get(at); }
    private boolean eat(Token.Type type) {
        if (peek().type() != type) return false;
        at++;
        return true;
    }
    private void need(Token.Type type) { require(eat(type), BAD); }
    private boolean word(String value) {
        if (peek().type() != IDENT || !peek().lexeme().equals(value)) return false;
        at++;
        return true;
    }
    private String id() {
        Token t = peek();
        need(IDENT);
        return t.lexeme();
    }
    private String name() {
        String s = id();
        require(s.length() <= 64 && !Set.of("_","regex","regex!","Regex","Pattern","int","string",
                "first","on","bool").contains(s) && s.chars().allMatch(c ->
                c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9')
                && names.add(s), "E_REGEX_NAME");
        return s;
    }
    private long number() {
        Token t = peek();
        need(INT);
        String digits = t.lexeme().replace("_", "");
        require(digits.chars().allMatch(c -> c >= '0' && c <= '9'), BAD);
        try { return Long.parseLong(digits); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(BAD); }
    }
    private String string() {
        Token t = peek();
        need(STRING);
        require(t.stringQuote() == '"' || t.stringQuote() == '\'', BAD);
        require(t.lexeme().getBytes(StandardCharsets.UTF_8).length <= 256, LIMIT);
        return t.lexeme();
    }
    private Descriptor descriptor(int depth) {
        require(depth <= 32, LIMIT);
        if (word("regex!")) {
            Expr operand = regex.get(id());
            require(operand != null, "E_REGEX_OPERAND");
            return new Descriptor(operand, null);
        }
        if (word("on")) return new Descriptor(null, number());
        if (eat(IS)) {
            require(word("int"), BAD);
            return new Descriptor(null, null);
        }
        String key = id();
        Projection fn = functions.get(key);
        if (fn != null) {
            need(LPAREN);
            Descriptor result = null;
            for (int i = 0; i < fn.arity; i++) {
                if (i > 0) need(COMMA);
                Descriptor arg = descriptor(depth+1);
                if (i == fn.slot) result = arg;
            }
            need(RPAREN);
            return Objects.requireNonNull(result);
        }
        long index = 0;
        if (arrays.contains(key)) {
            need(LBRACKET);
            index = number();
            need(RBRACKET);
        }
        List<Descriptor> list = patterns.get(key);
        require(list != null && index < list.size(), "E_PATTERN_INDEX");
        return list.get((int)index);
    }
    private void constant() {
        require(names.size() < 64, LIMIT);
        if (word("Regex")) {
            String key = name();
            need(EQUAL);
            require(word("Regex"), BAD);
            need(LPAREN);
            regex.put(key, RegexAutomatonV1.parse(string()));
            need(RPAREN);
        } else {
            require(word("Pattern"), BAD);
            boolean array = eat(LBRACKET);
            if (array) need(RBRACKET);
            String key = name();
            need(EQUAL);
            List<Descriptor> parts = new ArrayList<>();
            if (array) {
                need(LBRACKET);
                do {
                    require(parts.size() < 64, LIMIT);
                    Descriptor part = descriptor(0);
                    require(part.regex != null || !parts.contains(part), "E_PATTERN_DUPLICATE");
                    parts.add(part);
                } while (eat(COMMA));
                need(RBRACKET);
                arrays.add(key);
            } else parts.add(descriptor(0));
            patterns.put(key, parts);
        }
        need(SEMICOLON);
    }
    private void projection() {
        require(functions.size() < 32, LIMIT);
        need(FNC);
        String fn = name();
        need(LPAREN);
        List<String> params = new ArrayList<>();
        do {
            require(params.size() < 16, LIMIT);
            require(word("Pattern"), BAD);
            params.add(name());
        } while (eat(COMMA));
        need(RPAREN);
        need(COLON);
        require(word("Pattern"), BAD);
        need(LBRACE);
        need(RETURN);
        int slot = params.indexOf(id());
        require(slot >= 0, "E_PATTERN_RETURN");
        need(SEMICOLON);
        need(RBRACE);
        names.removeAll(params);
        functions.put(fn, new Projection(params.size(),slot));
    }
    private String program() {
        while (eat(CONST)) constant();
        need(DEFINE);
        while (!eat(PUB)) { projection(); need(DEFINE); }
        need(FNC);
        String export = name();
        need(LPAREN);
        String arg = word("int") ? name() : null;
        need(RPAREN);
        require(!export.equals("main") || arg == null, "E_ENTRY");
        if (!eat(COLON)) need(ARROW);
        require(word("int"), BAD);
        need(LBRACE);
        String subject = null;
        if (arg != null) {
            need(CONST);
            require(word("string"), BAD);
            subject = name();
            need(EQUAL);
            Token hole = peek();
            need(TEMPLATE_LITERAL);
            require(hole.stringQuote() == '@' && hole.lexeme().equals("@|${"+arg+"}|"), BAD);
            need(SEMICOLON);
        }
        need(RETURN);
        need(MATCH);
        need(LT);
        require(word("int"), BAD);
        need(GT);
        boolean first = eat(FIRST) || word("first");
        String literal = null;
        if (subject == null) literal = string();
        else require(word(subject), BAD);
        need(OVER);
        List<Expr> arms = new ArrayList<>();
        List<Long> values = new ArrayList<>();
        Long fallback = null;
        do {
            require(fallback == null, "E_REGEX_UNREACHABLE");
            if (word("_")) {
                need(ARROW);
                fallback = number();
            } else {
                require(arms.size() < 16, LIMIT);
                Descriptor d = descriptor(0);
                require(d.regex != null, "E_REGEX_DOMAIN");
                arms.add(d.regex);
                need(ARROW);
                values.add(number());
            }
        } while (eat(COMMA));
        need(END);
        need(SEMICOLON);
        need(RBRACE);
        need(EOF);
        require(!arms.isEmpty(), BAD);
        return emit(RegexAutomatonV1.compile(arms, values, fallback, first), literal);
    }

    /** All embedded data is numeric. Never splice source names or regex text. */
    private static String emit(Plan plan, String literal) {
        StringBuilder src = new StringBuilder("public final class AttoRegexGuest {\n");
        src.append("  private static final int[] CUTS = {");
        for (int cp : plan.cuts()) src.append(cp).append(',');
        src.append("};\n  private static final long[] RESULTS = {");
        for (long value : plan.results()) src.append(value).append("L,");
        src.append("};\n");
        // Bound initializer method sizes even at the 16384-transition limit.
        int[] rows = plan.rows();
        for (int i = 0; i < rows.length; i += 512) {
            src.append("  private static short[] part").append(i).append("(){return new short[]{");
            for (int j=i; j<Math.min(i+512,rows.length); j++) src.append(rows[j]).append(',');
            src.append("};}\n");
        }
        src.append("  private static final short[][] ROWS = {");
        for (int i = 0; i < rows.length; i += 512) src.append("part").append(i).append("(),");
        src.append("""
                };
                  private static int step(int q, int cp) {
                    int lo=0, hi=CUTS.length;
                    while(lo+1<hi) {
                      int mid=(lo+hi)>>>1;
                      if(CUTS[mid]<=cp) lo=mid; else hi=mid;
                    }
                    int k=q*CUTS.length+lo;
                    return ROWS[k>>>9][k&511];
                  }
                """);
        if (literal != null) {
            src.append("  public static long run(){int q=0;\n");
            literal.codePoints().forEach(cp -> src.append("    q=step(q,").append(cp).append(");\n"));
        } else {
            // Accumulate in the negative domain. Long.MIN_VALUE never needs negating.
            src.append("""
                      public static long run(long n){
                        int q=n<0 ? step(0,45) : 0;
                        long negative=n>0 ? -n : n;
                        for(long d=1000000000000000000L; d>0; d/=10) {
                          if(d==1 || negative<=-d) q=step(q,48-(int)((negative/d)%10));
                        }
                    """);
        }
        return src.append("    return RESULTS[q];\n  }\n}\n").toString();
    }
    public static String emitJava(String source) { return new RegexGuestV1(source).program(); }

    public static int command(String[] args) throws IOException {
        require(args.length == 4 && args[0].equals("--regex-guest-v1") && args[1].endsWith(".atto")
                && args[2].equals("-o") && Path.of(args[3]).endsWith("AttoRegexGuest.java"), "E_REGEX_ARGS");
        Path input = Path.of(args[1]), output = Path.of(args[3]).toAbsolutePath();
        require(Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS), "E_REGEX_INPUT");
        byte[] bytes;
        try (var in = Files.newInputStream(input, LinkOption.NOFOLLOW_LINKS)) {
            bytes = in.readNBytes(65537);
        }
        require(bytes.length <= 65536, LIMIT);
        String code = emitJava(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        Path temp = Files.createTempFile(output.getParent(), ".atto-regex-", ".tmp");
        try {
            Files.writeString(temp, code, StandardCharsets.UTF_8);
            Files.move(temp, output);
        } finally { Files.deleteIfExists(temp); }
        return 0;
    }
}

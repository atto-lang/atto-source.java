package dev.oreslang.parser;

import java.util.*;
import static dev.oreslang.parser.Token.Type.*;
import static dev.oreslang.parser.SchemaBody.*;

public final class SchemaBodyTokenTest {
    private static int checks;
    private static final Map<String, Token.Type> WORDS = Map.of("define", DEFINE, "pub", PUB, "as", AS, "end", END, "extends", EXTENDS, "implements", IMPLEMENTS, "conforms", CONFORMS, ";", SEMICOLON);
    private static List<Token> tokens(String source) {
        var result = new ArrayList<Token>();
        for (String s : source.replace(";", " ; ").strip().split("\\s+")) result.add(new Token(WORDS.getOrDefault(s, IDENT), s, 1, 1));
        result.add(new Token(EOF, "", 1, 1));
        return result;
    }
    private static String export(String source, List<Identity> ids) { return canonicalTokens(tokens(source), "u", "user", ids); }
    private static void check(boolean v) { if (!v) throw new AssertionError("check " + checks); checks++; }
    private static void reject(Runnable f) { try { f.run(); } catch (IllegalArgumentException expected) { check(true); return; } throw new AssertionError("accepted malformed schema"); }
    private record Profile(String type, boolean required, boolean nullable) {
        String field(String name) { return (required ? "" : "optional ") + (nullable ? "nullable " : "") + type + " " + name + ";"; }
        String json(String id, String name) { return String.format("{\"id\":\"%s\",\"name\":\"%s\",\"nullable\":%s,\"required\":%s,\"type\":\"%s\"}", id, name, nullable, required, type); }
    }
    public static void main(String[] args) {
        var ids = List.of(new Identity("b", "name"), new Identity("a", "age"));
        String source = "define schema user as optional nullable string name; i64 age; end";
        String expected = "{\"objects\":[{\"fields\":[{\"id\":\"a\",\"name\":\"age\",\"nullable\":false,\"required\":true,\"type\":\"i64\"},{\"id\":\"b\",\"name\":\"name\",\"nullable\":true,\"required\":false,\"type\":\"string\"}],\"id\":\"u\",\"kind\":\"record\",\"name\":\"user\"}],\"profile\":\"data\",\"schema\":\"atto.schema-ir.scalar.v1\"}";
        check(export(source, ids).equals(expected));
        for (String bad : List.of(source.replace("define", "define pub"), source.replace(" as", " extends base as"), source.replace(" as", " conforms c as"), source.replace(" as", " implements i as"), source.replace("i64 age;", "i64 age; i64 age;"), source.replace("i64 age;", "i64 age"), source.replace("optional nullable", "nullable optional"), source.replace("i64", "f64"), source + " end", source.substring(0, source.length()-4))) reject(() -> export(bad, ids));
        reject(() -> export(source, List.of(ids.getFirst())));
        reject(() -> export(source, List.of(ids.getFirst(), ids.getFirst())));
        reject(() -> export(source, List.of(new Identity("a", "age"), new Identity("a", "name"))));
        reject(() -> export(source, List.of(ids.getFirst(), ids.getLast(), new Identity("c", "extra"))));
        var profiles = new ArrayList<Profile>();
        for (String type : List.of("bool", "i64", "string", "bytes")) for (boolean req : new boolean[]{false,true}) for (boolean nullable : new boolean[]{false,true}) profiles.add(new Profile(type, req, nullable));
        for (var a : profiles) for (var b : profiles) {
            String first = "define schema user as " + a.field("age") + " " + b.field("name") + " end";
            String reverse = "define schema user as " + b.field("name") + " " + a.field("age") + " end";
            String oracle = "{\"objects\":[{\"fields\":[" + a.json("a","age") + "," + b.json("b","name") + "],\"id\":\"u\",\"kind\":\"record\",\"name\":\"user\"}],\"profile\":\"data\",\"schema\":\"atto.schema-ir.scalar.v1\"}";
            check(export(first,ids).equals(oracle));
            check(export(reverse,ids.reversed()).equals(oracle));
        }
        check(export("define schema user as end", List.of()).contains("\"fields\":[]"));
        System.out.println(checks + " checks; 256 ordered two-field profiles");
    }
}

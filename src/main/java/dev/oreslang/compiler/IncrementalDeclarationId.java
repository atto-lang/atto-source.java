package dev.oreslang.compiler;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** Experimental shared DeclId v1 encoder. Resolver inputs are already canonical.
 * No parsing, package resolution, overload selection or cache authority here. */
public record IncrementalDeclarationId(
        String packageInstance, String scopeKind, String scope,
        List<String> enclosing, String kind, String name, List<String> overload) {
    private static final Set<String> KINDS = Set.of("function", "method", "constructor",
            "type", "field", "actor", "constant");
    private static final byte[] DOMAIN = "atto.incremental.decl-id.v1\0".getBytes(StandardCharsets.US_ASCII);

    public IncrementalDeclarationId {
        if (enclosing == null || overload == null) throw new IllegalArgumentException("missing identity sequence");
        if (enclosing.size() > 128 || overload.size() > 128)
            throw new IllegalArgumentException("identity sequence exceeds bound");
        enclosing = List.copyOf(enclosing);
        overload = List.copyOf(overload);
    }

    private static byte[] text(String value, int maximum) {
        if (value == null || value.isEmpty() || value.length() > maximum)
            throw new IllegalArgumentException("invalid identity component");
        if (value.chars().anyMatch(c -> c < 32 || c == 127))
            throw new IllegalArgumentException("control character in identity");
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value));
            if (encoded.remaining() > maximum) throw new IllegalArgumentException("identity byte bound");
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("invalid Unicode identity", malformed);
        }
    }

    private static void count(ByteArrayOutputStream out, int n) {
        out.writeBytes(ByteBuffer.allocate(4).putInt(n).array());
    }

    private static void field(ByteArrayOutputStream out, String value) {
        byte[] bytes = text(value, 4096);
        count(out, bytes.length);
        out.writeBytes(bytes);
        if (out.size() > 65536) throw new IllegalArgumentException("declaration identity exceeds bound");
    }

    private static void sequence(ByteArrayOutputStream out, List<String> values) {
        count(out, values.size());
        for (String value : values) field(out, value);
    }

    /** Same ASCII segment grammar as the canonical v1 contract, without recursion. */
    private static boolean validNamespace(String value) {
        boolean atStart = true;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean letter = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
            if (atStart) {
                if (!letter) return false;
                atStart = false;
            } else if (c == '.') {
                atStart = true;
            } else if (!letter && !(c >= '0' && c <= '9')) {
                return false;
            }
        }
        return !atStart;
    }

    public byte[] canonical() {
        text(packageInstance, 512);
        text(scope, 4096);
        text(name, 512);
        if (kind == null || !KINDS.contains(kind)) throw new IllegalArgumentException("unsupported declaration kind");
        int tag;
        if ("namespace".equals(scopeKind)) {
            if (!validNamespace(scope))
                throw new IllegalArgumentException("invalid namespace");
            tag = 'N';
        } else if ("file".equals(scopeKind)) {
            if (!scope.endsWith(".atto") || scope.contains("\\") || scope.contains(":"))
                throw new IllegalArgumentException("invalid file scope");
            for (String part : scope.split("/", -1))
                if (part.isEmpty() || part.equals(".") || part.equals(".."))
                    throw new IllegalArgumentException("invalid file scope");
            tag = 'F';
        } else throw new IllegalArgumentException("invalid scope kind");
        var out = new ByteArrayOutputStream();
        out.writeBytes(DOMAIN);
        field(out, packageInstance);
        out.write(tag);
        field(out, scope);
        sequence(out, enclosing);
        field(out, kind);
        field(out, name);
        sequence(out, overload);
        if (out.size() > 65536) throw new IllegalArgumentException("declaration identity exceeds bound");
        return out.toByteArray();
    }

    public String digest() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}

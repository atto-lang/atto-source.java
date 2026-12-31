import dev.oreslang.parser.Lexer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Rejection-only lexical probe. Exit 2 means no supported verdict. */
public final class LexerDiagnosticsV4 {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !args[0].matches("[a-f0-9]{40}") || args[0].matches("0+")) {
            System.exit(2);
        }
        byte[] bytes = System.in.readNBytes(65537);
        if (bytes.length > 65536) System.exit(2);
        String source;
        try {
            source = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException invalid) {
            System.exit(2);
            return;
        }
        if (source.indexOf(0) >= 0 || source.startsWith("\uFEFF")) System.exit(2);
        try {
            new Lexer(source).scan();
        } catch (Lexer.SourceDiagnostic d) {
            String message = switch (d.code) {
                case "E_REMOVED_RT_FAIL" -> "use typed throw! or raise!";
                case "E_BANG_KEYWORD_WHITESPACE" -> "whitespace required after bang keyword";
                default -> null;
            };
            if (message == null) System.exit(2);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            int start = source.substring(0, d.startOffset).getBytes(StandardCharsets.UTF_8).length;
            int end = source.substring(0, d.endOffset).getBytes(StandardCharsets.UTF_8).length;
            System.out.println("""
                {"schema":"atto-compiler-diagnostics-v4","unit":"main.atto","compiler":"atto-source.java",\
                "compiler_version":"lexer-v4","compiler_git_sha":"%s","source_sha256":"%s",\
                "backend":"java","target":"jvm","outcome":"rejected","profile_compliance":"NOT_VERIFIED",\
                "diagnostics":[{"code":"%s","severity":"error","message":"%s","phase":"lex","category":"syntax",\
                "primary_span":{"start_byte":%d,"end_byte":%d},"related":[],\
                "expected":null,"actual":null,"rule":null,"fixes":[]}]}""".formatted(
                    args[0], hash, d.code, message, start, end));
            System.exit(1);
        } catch (IllegalArgumentException unsupported) {
            System.exit(2);
        }
        System.exit(2);
    }
}

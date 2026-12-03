package dev.oreslang;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;
final class DirectStaticPatternGuestTest {
    @Test void orderedScalarDescriptorsExecute() throws Exception {
        for (String defs : new String[]{
                "const Pattern[] ps = [on 5, on 7];",
                "const Pattern[] ps = [on 5, is int];"}) {
            String src = defs + """
                pub fnc main(): void {
                    val int result = match<int> 7 over
                        ps[1] -> 42;
                        %s
                    end;
                    stdio.println(result);
                    return;
                }
                """.formatted(defs.contains("is int") ? "" : "_ -> 0;");
            var typed=TypeChecker.check(Parser.parse(src));
            OwnershipChecker.check(typed);
            var out=new ByteArrayOutputStream();
            try (Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()) {
                ctx.eval(Source.newBuilder(OresLanguage.ID,src,"direct-pattern.ores").mimeType(OresLanguage.MIME_TYPE).build());
            }
            assertEquals("42",out.toString(StandardCharsets.UTF_8).trim());
        }
    }
    @Test void invalidIndicesAndEscapesReject() {
        for(String arm : new String[]{"ps[-1]", "ps[2]", "ps[i]", "ps[0+0]", "ps"}) {
            String src="const Pattern[] ps = [on 5,on 7]; fnc f(): int { return match<int> 7 over "+arm+" -> 42; _ -> 0; end; }";
            assertThrows(IllegalArgumentException.class,()->Parser.parse(src),arm);
        }
        assertThrows(IllegalArgumentException.class,()->Parser.parse("const Pattern[] ps = [on 5,on 7]; fnc f(): int { return ps[0]; }"));
    }
}

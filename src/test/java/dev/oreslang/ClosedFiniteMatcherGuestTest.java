package dev.oreslang;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import dev.oreslang.types.OwnershipChecker;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import static org.junit.jupiter.api.Assertions.*;
final class ClosedFiniteMatcherGuestTest {
    private static String source(String decl,String type,String arg,String arms) {
        return decl+" fnc classify("+type+" v): int { return match<int> v over "+arms+" end; } pub fnc main(): void { stdio.println(classify("+arg+")); return; }";
    }
    private static void run(String src) throws Exception {
        OwnershipChecker.check(TypeChecker.check(Parser.parse(src)));
        var out=new ByteArrayOutputStream();
        try(Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).out(out).build()){
            ctx.eval(Source.newBuilder(OresLanguage.ID,src,"finite-matcher.atto").mimeType(OresLanguage.MIME_TYPE).build());
        }
        assertEquals("42",out.toString(StandardCharsets.UTF_8).trim(),src);
    }
    @Test void equalityAndFullWidth() throws Exception {
        String decl="const Pattern p = match |x| -> x eq 5 || x eq 4294967301;";
        run(source(decl,"int","5","p -> 42; _ -> 0;"));
        run(source(decl,"int","4294967301","p -> 42; _ -> 0;"));
        run(source(decl,"int","6","p -> 0; _ -> 42;"));
        run(source("const Pattern[] ps = [on 1,match |x| -> x eq -9223372036854775808 || x eq 9223372036854775807];","int","-9223372036854775808","ps[0] -> 0; ps[1] -> 42; _ -> 0;"));
    }
    @Test void maximumWidth() throws Exception {
        String pred=LongStream.range(0,62).mapToObj(n->"x eq "+n).collect(Collectors.joining(" || "))+" || x eq -9223372036854775808 || x eq 9223372036854775807";
        String decl="const Pattern p = match |x| -> "+pred+";";
        run(source(decl,"int","9223372036854775807","p -> 42; _ -> 0;"));
        run(source(decl,"int","4294967296","p -> 0; _ -> 42;"));
        assertThrows(RuntimeException.class,()->Parser.parse("const Pattern p = match |x| -> "+pred+" || x eq 62; fnc f(): int { return 42; }"));
    }
    @Test void wrongTypesAndUnsafeFormsReject() {
        String decl="const Pattern p = match |x| -> x eq 5 || x eq 7;";
        for(String bad:new String[]{
            source(decl,"bool","true","p -> 42; _ -> 0;"),
            source(decl,"float","5.0","p -> 42; _ -> 0;"),
            source(decl,"int","5","p -> 42; on 7 -> 0; _ -> 0;"),
            source(decl,"int","5","p -> 42;"),
            source(decl,"int","5","p when true -> 42; _ -> 0;"),
            decl+" fnc f(): int { return p; }",
            "const Pattern p = match |x| -> y eq 5; fnc f(): int { return 42; }",
            "const Pattern p = match |x| -> x eq y; fnc f(): int { return 42; }",
            "const Pattern p = match |x| -> x eq 5 || x eq 5; fnc f(): int { return 42; }",
            "const Pattern p = match |x| -> x eq 9223372036854775808; fnc f(): int { return 42; }",
            "const Pattern p = match |x| -> call(x); fnc f(): int { return 42; }",
            decl+" fnc f(): int { match 5 over p -> { return 42; } _ -> { return 0; } end }"
        }) assertThrows(RuntimeException.class,()->TypeChecker.check(Parser.parse(bad)),bad);
    }
}

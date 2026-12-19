package dev.oreslang;
import dev.oreslang.ast.Ast;
import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
final class FreshMethodNumericProvenanceTest {
    @Test void exactFreshReceiverPreservesSourceWidthThroughEverySpelling() {
        for(String prefix:new String[]{"int <-","int •","<int>","<int> <-","<int> •"}) {
            String src="define class C as pub mtd "+prefix+" value(int x){return x*2;} end pub fnc main():int{return new C().value(21);}";
            Ast.Program checked=OresCompiler.parseAndTypeCheckVersionedAtto(src,2);
            String unit="fresh-method-width.atto";
            try(Context ctx=Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build();
                OresLanguage.PrecheckedProgramScope ignored=OresLanguage.openPrecheckedProgram(unit,src,checked)) {
                assertEquals(42L,ctx.eval(Source.newBuilder(OresLanguage.ID,src,unit).mimeType(OresLanguage.MIME_TYPE).buildLiteral()).asLong());
            }
        }
    }
    @Test void widthMismatchAndOpenReceiverRemainRejected() {
        String narrow="define class C as pub mtd <i8> value(){return 42;} end pub fnc main():int{return new C().value();}";
        assertThrows(IllegalArgumentException.class,()->OresCompiler.parseAndTypeCheckVersionedAtto(narrow,2));
        String open="define class C as pub mtd <int> value(){return 42;} end pub fnc read(C c):int{return c.value();}";
        assertThrows(IllegalArgumentException.class,()->OresCompiler.parseAndTypeCheckVersionedAtto(open,2));
    }
}

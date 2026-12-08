package dev.oreslang;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
final class NominalWrappedReturnFirstTest {
    @Test void wrappedRequiredAndConcreteSlotsTypecheckInBothParsers() {
        for(String kind:new String[]{"interface","abstract class","class"}) {
            for(String marker:new String[]{"","mtd "}) {
                for(String prefix:new String[]{"int <-","int •","<int>","<int> <-","<int> •"}) {
                    String method=marker+prefix+" value(int x)";
                    String src;
                    if(kind.equals("class")) src="define class C as pub "+method+" { return x * 2; } end";
                    else src="define "+kind+" C as "+(kind.equals("interface")?"":"pub ")+method+"; end";
                    assertDoesNotThrow(()->TypeChecker.check(Parser.parse(src)),src);
                    assertDoesNotThrow(()->Parser.parseVersionedAtto(src,2),src);
                }
            }
        }
    }
    @Test void malformedAndDuplicateRequiredSlotsFail() {
        for(String bad:new String[]{"<int> <- • value();","<int> • <- value();","<int> < - value();","<int> value(): int;","<int> value() {return 42;}"}) {
            assertThrows(IllegalArgumentException.class,()->Parser.parse("define interface C as "+bad+" end"),bad);
        }
        assertThrows(IllegalArgumentException.class,()->TypeChecker.check(Parser.parse("define abstract class C as pub <int> value(); pub int <- value(); end")));
        assertThrows(IllegalArgumentException.class,()->Parser.parse("define class C as pub <int> value(); end"));
        assertThrows(IllegalArgumentException.class,()->Parser.parse("define abstract class C as pub abstract <int> value(){return 42;} end"));
    }
}

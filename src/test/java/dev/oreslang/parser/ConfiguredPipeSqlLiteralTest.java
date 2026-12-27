package dev.oreslang.parser;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ConfiguredPipeSqlLiteralTest {
    @Test void configuredStaticForms() {
        var simple = ConfiguredSqlLiteralV1.parse("<>@|SELECT 1|;", 0);
        assertEquals("SELECT 1", simple.payload());
        assertEquals(';', "<>@|SELECT 1|;".charAt(simple.next()));
        String source = "<Postgres>@@<<EOF|SELECT a || b FROM t<<EOF|;";
        var custom = ConfiguredSqlLiteralV1.parse(source, 0);
        assertEquals("SELECT a || b FROM t", custom.payload());
        assertEquals(';', source.charAt(custom.next()));
        assertEquals("SELECT 1", ConfiguredSqlLiteralV1.parse("<trim=true>@@SQL|\r\n SELECT 1 \nSQL|", 0).payload());
        assertEquals(" SELECT 1 ", ConfiguredSqlLiteralV1.parse("<>@@333| SELECT 1 333|", 0).payload());
    }
    @Test void preserveLegacyAndFailClosed() {
        assertEquals("SELECT 1", ConfiguredSqlLiteralV1.parse("<>\"SELECT 1\"", 0).payload());
        assertEquals("SELECT 1", ConfiguredSqlLiteralV1.parse("<>|\"SELECT 1\"|", 0).payload());
        for (String source : new String[]{"<>@@|x|", "<>@@SQL|x", "<>@@SQL|SELECT ${x}SQL|", "<schema=Foo>@@SQL|SELECT 1SQL|", "<> @@SQL|SELECT 1SQL|"}) {
            assertThrows(IllegalArgumentException.class, () -> ConfiguredSqlLiteralV1.parse(source, 0));
        }
    }
}

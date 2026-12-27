package dev.oreslang.parser;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public final class ArchitectureMetadataInspectionTest {
    @Test void syntheticTokenControls() { ArchitectureMetadataTokenTest.main(new String[0]); }
    @Test void commonPreviewAdmission() {
        for (String word : new String[]{"abstract","actor","arr","as","async","await","block","break","catch","cb","class","conforms","const","continue","contract","cpu","def","default","defer","define","do","done","elif","else","elseif","end","eq","export","extends","false","fi","finally","fnc","for","from","generator","gpu","guard","if","ifnot","impl","implements","import","interface","is","isoactor","let","loop","match","matches","module","mut","namespace","nb","neq","new","nlex","null","obj","of","over","panic","private","pub","quantum","raise","readch","recover","return","routine","rt","select","self","shared","spawn","static","stop","struct","super","susp","suspends","switch","then","throw","trait","trap","true","try","type","typeof","types","unless","unsafe","untrusted","val","void","while","writech","yield"})
            assertThrows(IllegalArgumentException.class, () -> ArchitectureMetadataInspection.inspect("define arch " + word + " as end"));
        assertEquals(ArchitectureMetadataInspection.inspect("define arch X as end"), ArchitectureMetadataInspection.inspect("define arch X as\r\nend\r\n"));
        for (String source : new String[]{"define arch X as end // é","define arch X as\rend","define arch X as end" + " ".repeat(32768)})
            assertThrows(IllegalArgumentException.class, () -> ArchitectureMetadataInspection.inspect(source));
    }
    @Test void compilerLexerPreview() {
        String a = ArchitectureMetadataInspection.inspect("define architecture Empty as end");
        assertEquals(a, ArchitectureMetadataInspection.inspect("/* alias */ define arch Empty as end"));
        assertNotEquals(a, ArchitectureMetadataInspection.inspect("define arch Different as end"));
        assertTrue(a.contains("\"complete\":false"));
        assertTrue(ArchitectureMetadataInspection.inspect("define topic Event as payload: int; end").contains("\"payload\":\"int\""));
        assertTrue(ArchitectureMetadataInspection.inspect("define arch Empty as end define deployment Local as architecture: Empty; end").contains("\"architecture\":\"Empty\""));
        for (String s : new String[]{"define architecture Empty as end define arch Empty as end","define deployment Local as architecture: Missing; end","define architecture Empty as","define topic Event as payload: int; end unexpected","define arch X as component A: T; dependency A -> B: communication; end","define arch susp as end"})
            assertThrows(IllegalArgumentException.class, () -> ArchitectureMetadataInspection.inspect(s));
    }
}

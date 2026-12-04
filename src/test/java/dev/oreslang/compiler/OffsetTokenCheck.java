package dev.oreslang.compiler;
import dev.oreslang.parser.Token;
public final class OffsetTokenCheck {
    public static void main(String[] args) {
        int cases=0;
        for (String newline : new String[]{"\n","\r\n"}) {
            String source="pub fnc main() -> int {" + newline + "  /*😀*/ return expand! literal(const 42);" + newline + "}";
            int offset=source.indexOf("expand!");
            var token=new Token(Token.Type.IDENT,"expand",2,17,offset);
            if (token.utf16Offset()!=offset || token.column()!=17 || token.line()!=2) throw new AssertionError();
            if (!new SourceIdentityCoordinateIndex(source).at(token.utf16Offset()).equals(new SourceIdentityCoordinates.Position(2,16))) throw new AssertionError();
            cases++;
        }
        if (new Token(Token.Type.IDENT,"x",1,1).utf16Offset()!=-1) throw new AssertionError();
        try {new Token(Token.Type.IDENT,"x",1,1,-2); throw new AssertionError();} catch (IllegalArgumentException expected) { }
        System.out.println(cases+" snapshot-offset conversions, unknown-offset compatibility and negative offset rejection passed (manually constructed tokens)");
    }
}

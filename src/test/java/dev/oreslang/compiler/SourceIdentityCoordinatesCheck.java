package dev.oreslang.compiler;

/** Host coordinate mapping checks; no lexer or macro expansion claim. */
public final class SourceIdentityCoordinatesCheck {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void reject(String source, int offset) {
        try { SourceIdentityCoordinates.at(source, offset); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid offset or source admitted");
    }
    public static void main(String[] args) {
        String[] symbols = {"a", "é", "\u0301", "\ud83d\ude00"};
        int cases = 0;
        for (int n=0; n<256; n++) {
            StringBuilder row = new StringBuilder();
            int value=n;
            for (int j=0;j<4;j++) { row.append(symbols[value % 4]); value /= 4; }
            String lf = row + "\n" + row;
            String crlf = row + "\r\n" + row;
            int offset=0;
            for(int column=1;column<=5;column++) {
                var expected = new SourceIdentityCoordinates.Position(1,column);
                check(SourceIdentityCoordinates.at(lf,offset).equals(expected));
                check(SourceIdentityCoordinates.at(crlf,offset).equals(expected));
                var second = new SourceIdentityCoordinates.Position(2,column);
                check(SourceIdentityCoordinates.at(lf,row.length()+1+offset).equals(second));
                check(SourceIdentityCoordinates.at(crlf,row.length()+2+offset).equals(second));
                if(column<5) offset += Character.charCount(row.codePointAt(offset));
                cases+=4;
            }
            reject(crlf,row.length()+1);
        }
        reject("\ud83d\ude00",1); reject("a\ud800",0); reject("\udc00a",2);
        reject("a\rb",0); reject("a",-1); reject("a",2); reject(null,0);
        check(SourceIdentityCoordinates.at("",0).equals(new SourceIdentityCoordinates.Position(1,1)));
        check(SourceIdentityCoordinates.at("\n\n",2).equals(new SourceIdentityCoordinates.Position(3,1)));
        System.out.printf("%d coordinate comparisons, %d rejection controls, 2 boundary checks passed%n",cases,256+7);
    }
}

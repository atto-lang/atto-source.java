package dev.oreslang.compiler;

import java.util.Objects;

public final class DebugSourceGrantChecks {
    private static int checks;
    private static void eq(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(expected + " != " + actual);
        checks++;
    }
    private static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { checks++; return; }
        throw new AssertionError("expected rejection");
    }
    private static DebugSourceGrant grant(String s) { return new DebugSourceGrant(s, "pkg/main.atto", DebugSourceGrant.sha256(s)); }
    private static DebugSourceGrant.Site single(String s) {
        int start = s.indexOf("expand!");
        int operand = s.indexOf("expr ", start) + 5;
        return grant(s).site(start, s.length(), 1, start + 1, operand, s.length() - 1);
    }
    public static void main(String[] args) {
        String s = "/*😀*/\r\n  expand! dbg(syntax expr 21 * 2)";
        var g = grant(s); int start = s.indexOf("expand!"), op = s.indexOf("21");
        var site = g.site(start, s.length(), 2, 3, op, s.length() - 1);
        eq("pkg/main.atto", site.path()); eq(2, site.line()); eq(3, site.column());
        eq("21 * 2", site.expression()); eq(DebugSourceGrant.sha256(s), site.sourceSha256());
        reject(() -> g.site(start, s.length(), 1, 3, op, s.length() - 1));
        reject(() -> g.site(start, s.length(), 2, 4, op, s.length() - 1));
        reject(() -> g.site(start, s.length(), 2, 3, op - 1, s.length() - 1));
        reject(() -> g.site(start, s.length() - 1, 2, 3, op, s.length() - 2));
        reject(() -> new DebugSourceGrant(s + " ", "x.atto", DebugSourceGrant.sha256(s)));
        for (String path : new String[]{"/x", "../x", "a/../x", "a//x", "a\\x", "x\n", "./x", "C:x"})
            reject(() -> new DebugSourceGrant(s, path, DebugSourceGrant.sha256(s)));
        for (String operand : new String[]{"secret", "42 /*secret*/", "\"password\"", "user.secret", "#ready", "true_secret", "42\u001b", "42/2"})
            reject(() -> single("expand! dbg(syntax expr " + operand + ")"));
        eq("expand! dbg(syntax expr 20 + 1) * 2", single("expand! dbg(syntax expr expand! dbg(syntax expr 20 + 1) * 2)").expression());
        eq("false ? 1 : 42", single("expand! dbg(syntax expr false ? 1 : 42)").expression());
        String marker = "expand! dbg()";
        eq(null, grant(marker).site(0, marker.length(), 1, 1, -1, -1).expression());
        reject(() -> grant(marker).site(0, marker.length(), 1, 1, -1, 0));
        reject(() -> single("expand! dbg(syntax expr " + "1".repeat(513) + ")"));
        reject(() -> grant("\ud800")); reject(() -> grant("\udc00"));
        reject(() -> grant("\0")); reject(() -> grant("x".repeat(16385)));
        String unicode = "/*😀*/ expand! dbg()";
        eq(7, grant(unicode).site(unicode.indexOf("expand!"), unicode.length(), 1, 7, -1, -1).column());
        System.out.println("DebugSourceGrant: " + checks + " checks passed (host only)");
    }
}

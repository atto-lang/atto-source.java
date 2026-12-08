package dev.oreslang.compiler;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.HashSet;
import java.util.ArrayList;

/** Standalone shared byte-contract regression; assertions cannot be disabled. */
public final class IncrementalDeclarationIdSelfTest {
    private static IncrementalDeclarationId id(String pkg, String scopeKind, String scope,
            List<String> enclosing, String kind, String name, List<String> overload) {
        return new IncrementalDeclarationId(pkg, scopeKind, scope, enclosing, kind, name, overload);
    }
    private static void check(boolean value) {
        if (!value) throw new AssertionError("declaration identity regression");
    }
    private static void rejects(Runnable action) {
        try { action.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid identity accepted");
    }
    public static void main(String[] args) {
        var base = id("workspace:shop", "namespace", "net.http", List.of(), "function", "send", List.of("int"));
        String golden = "6174746f2e696e6372656d656e74616c2e6465636c2d69642e763100"
                + "0000000e776f726b73706163653a73686f704e000000086e65742e68747470"
                + "000000000000000866756e6374696f6e0000000473656e640000000100000003696e74";
        check(HexFormat.of().formatHex(base.canonical()).equals(golden));
        check(base.digest().length() == 64);
        var variants = List.of(base,
                id("p_"+"a".repeat(64),"namespace","net.http",List.of(),"function","send",List.of("int")),
                id("p_"+"b".repeat(64),"namespace","net.http",List.of(),"function","send",List.of("int")),
                id("workspace:shop","file","net/http.atto",List.of(),"function","send",List.of("int")),
                id("workspace:shop","namespace","net.http",List.of(),"function","send",List.of("string")),
                id("workspace:shop","namespace","net.http",List.of("a","bc"),"method","send",List.of("int")),
                id("workspace:shop","namespace","net.http",List.of("ab","c"),"method","send",List.of("int")));
        check(new HashSet<>(variants.stream().map(IncrementalDeclarationId::digest).toList()).size()==variants.size());
        var u = id("workspace:shop","namespace","net.http",List.of(),"function","é",List.of());
        var v = id("workspace:shop","namespace","net.http",List.of(),"function","e\u0301",List.of());
        check(!Arrays.equals(u.canonical(),v.canonical()));
        rejects(()->id("workspace:shop","file","../x.atto",List.of(),"function","f",List.of()).canonical());
        rejects(()->id("workspace:shop","namespace","a..b",List.of(),"function","f",List.of()).canonical());
        rejects(()->id("workspace:shop","namespace","net.http",List.of(),"function","\ud800",List.of()).canonical());
        rejects(()->id("workspace:shop","namespace","net.http",List.of(),"function","f",
                java.util.Collections.nCopies(128,"x".repeat(4096))).canonical());
        var mutable = new ArrayList<>(List.of("int"));
        var snapshot = id("workspace:shop","namespace","net.http",List.of(),"function","send",mutable);
        mutable.set(0,"string");
        check(Arrays.equals(base.canonical(),snapshot.canonical()));
        System.out.println("DECL_ID_JAVA_PASS cases=9");
    }
}

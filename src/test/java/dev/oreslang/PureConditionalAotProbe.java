package dev.oreslang;

import dev.oreslang.compiler.PureConditionalCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class PureConditionalAotProbe {
    private static String source(String value) {
        return "pub fnc main(int x): int { const int y = " + value + "; return y; }";
    }

    private static void reject(String src, String reason) {
        try {
            PureConditionalCompiler.check(src);
            throw new AssertionError("accepted " + src);
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains(reason)) throw new AssertionError(src, expected);
        }
    }

    public static void main(String[] args) throws Exception {
        var programs = List.of(
            "if x > 10 then const int a = x * 2; a + 1; elif x > 0 then x else 0 fi",
            "if x eq 0 then 42 elif x * x > 99 then 7 else 3 fi",
            "if x > 0 then if x > 2 then 8 else 7 fi else 6 fi",
            "(x + 1) * (if x > 0 then x + 2 else x - 2 fi) + 3",
            "if x eq 0 then 42 else x + 9223372036854775807; 7 fi",
            "if x eq 1 then 42 elif (x + 9223372036854775807) > 0 then 1 else 2 fi",
            "if x > 0 then const int a = x + 1; a else const int a = x - 1; a fi",
            "if true then 42 else x + 9223372036854775807 fi",
            "x > 0 ? 1 : 2",
            "if x > 0 then 2, 3 else 4; 5; fi",
            "unless x > 0 then 8 elif x > 2 then 9 else 7 fi",
            "ifnot x eq 1 then 10 else 11 fi"
        );
        var sources = new java.util.ArrayList<String>();
        for (String p : programs) sources.add(source(p));
        String helpers = "pure fnc twice(int n): int { return n * 2; } "
                + "pure fnc plus_one(int n): int { return twice(n) + 1; } "
                + "pure fnc combine(int a, int b): int { return a * 10 + b; } ";
        sources.add(helpers + source("if x > 0 then plus_one(x) else twice(twice(x)) fi"));
        sources.add(helpers + source("if twice(x) > 4 then combine(x, 3) else combine(3, x) fi"));
        sources.add("pure fnc bump(int n): int { return n + 9223372036854775807; } "
                + source("if x eq 2 then 42 else bump(x) fi"));
        sources.add("pure fnc pick(int n): int { return if n > 0 then n else 0 fi; } "
                + source("if x eq 0 then 5 else pick(x) + 1 fi"));
        int id = 0;
        for (String src : sources) {
            var output = PureConditionalCompiler.compile(src);
            if (output.blocks() < 4) throw new AssertionError(src);
            Path dir = Files.createDirectories(Path.of(args[0], Integer.toString(id++)));
            Files.writeString(dir.resolve("AttoGuest.java"), output.javaSource());
            Files.writeString(dir.resolve("guest.c"), output.c());
        }
        reject(source("if x then 1 else 2 fi"), "BOOL");
        reject(source("if true then 1 elif x then 2 else 0 fi"), "BOOL");
        reject(source("if true then 1 else false fi"), "expected INT");
        reject(source("if true then 1 else io() fi"), "E_IF_EFFECT");
        reject(source("if true then 1 elif io() then 2 else 3 fi"), "E_IF_EFFECT");
        reject(source("if true then 1 else const int a = io(); a fi"), "E_IF_EFFECT");
        reject(source("if true then 1 else set x <- 4; 3 fi"), "E_IF_EFFECT");
        reject("pure fnc bad(int n): int { return io(); } pure fnc wrapper(int n): int { return bad(n); } "
                + source("if true then 1 else wrapper(x) fi"), "E_PURE_EFFECT");
        PureConditionalCompiler.check("pure fnc twice(int n): int { return n * 2; } "
                + source("if true then twice(x) else 3 fi"));
        for (String bad : List.of(
                "fnc sneaky(int n): int { return n; } " + source("if true then 1 else sneaky(x) fi"),
                "pure fnc loop_fn(int n): int { return loop_fn(n); } " + source("if true then 1 else loop_fn(x) fi"))) {
            try {
                PureConditionalCompiler.compile(bad);
                throw new AssertionError("unexpected lowering " + bad);
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().contains("E_IF_EFFECT") && !e.getMessage().contains("recursive helper"))
                    throw e;
            }
        }
        System.out.println(id + " programs emitted, 9 typed and 2 negative lowering checks passed");
    }
}

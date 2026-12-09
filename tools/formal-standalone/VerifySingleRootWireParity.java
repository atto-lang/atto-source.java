package dev.oreslang.compiler;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Kind;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Node;
import static dev.oreslang.compiler.ExceptionalPathSidecarV1.Boundary;

/** Real Java encoders, synthetic checked-graph fixtures from Rust's v1 contract.
 * Does not execute either frontend, Rust, AttoIndex, or a compiled guest. */
public final class VerifySingleRootWireParity {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("single-root wire contract mismatch");
    }
    private static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static void compare(String source, String unit, Kind event) {
        String digest = hash(source);
        var lexical = new ArrayList<ExceptionalSiteSkeletonV1.Node>();
        lexical.add(new ExceptionalSiteSkeletonV1.Node(-1, ExceptionalSiteSkeletonV1.Kind.ROOT));
        lexical.add(new ExceptionalSiteSkeletonV1.Node(0, ExceptionalSiteSkeletonV1.Kind.GAP));
        if (event != null) lexical.add(new ExceptionalSiteSkeletonV1.Node(0,
                ExceptionalSiteSkeletonV1.Kind.valueOf(event.name())));
        var call = ExceptionalCallSidecarV1.encode(unit, ExceptionalSiteSidecarV1.digest(source),
                ExceptionalSiteSidecarV1.Profile.COMPATIBILITY,
                List.of(new ExceptionalSiteSidecarV1.Function(0,0,0,"main",lexical)), List.of());
        String sites = "atto-error-sites-v1\t" + unit + "\t" + digest
                + "\tCOMPATIBILITY\tPARTIAL\nF\t0\t0\t0\t6d61696e\nN\t-1\tROOT\nN\t0\tGAP\n"
                + (event == null ? "E\nZ\t1\t2\n" : "N\t0\t" + event + "\nE\nZ\t1\t3\n");
        String calls = "atto-error-calls-v1\t" + hash(sites) + "\tPARTIAL\nZ\t0\n";
        check(call.sites().equals(sites));
        check(call.calls().equals(calls));
        List<Node> graph = event == null ? List.of(new Node(Kind.RETURN,List.of())) : List.of(
                new Node(Kind.STEP,List.of(1,2)), new Node(Kind.GAP,List.of()),
                new Node(event,List.of(1,3)), new Node(Kind.PROPAGATE,List.of()));
        var actual = ExceptionalObligationSidecarV1.encode(call.calls(),0,0,Boundary.CLOSED,digest,
                graph,event == null ? Map.of() : Map.of(2,"Error"));
        String path = "atto-path-outcomes-v1\t" + hash(calls) + "\t0\t0\tCLOSED\tPARTIAL\n"
                + (event == null ? "N\t0\tRETURN\nZ\t1\t0\n" : "N\t0\tSTEP\t1\t2\nN\t1\tGAP\nN\t2\t"
                        + event + "\t1\t3\nN\t3\tPROPAGATE\nZ\t4\t4\n");
        check(actual.path().equals(path));
        String prefix = "atto-path-obligations-v1\t" + hash(path) + "\tPARTIAL\n";
        if (event == null) {
            check(actual.obligations().equals(prefix + "N\t0\tRETURN\nZ\t0\t1\n"));
        } else {
            String javaHint = hash("atto-java-unverified-constructor-v1\n" + digest + "\nError\n");
            String rustHint = hash("atto-rust-unverified-constructor-v1\n" + digest + "\nError\n");
            check(!javaHint.equals(rustHint));
            String row = "O\t0\t2\t" + event + "\t";
            String tail = "\nN\t0\tPASS\nN\t1\tGAP\nN\t2\tISSUE\t0\nN\t3\tTRANSFER\t0\nZ\t1\t4\n";
            check(actual.obligations().equals(prefix + row + javaHint + tail));
            check(!actual.obligations().equals(prefix + row + rustHint + tail));
            check(!actual.obligations().contains("\tCLAIM\t"));
            check(!actual.obligations().contains("\tDISCHARGE\t"));
            check(!actual.obligations().contains("\tTRAP\t"));
        }
    }
    public static void main(String[] args) {
        int cases = 0;
        for (String unit : List.of("src/main.atto", "logical/main", "a".repeat(512), "a_b-1.atto")) {
            for (String suffix : List.of("", "\n", " // \u00e9", " // \ud83d\ude00")) {
                compare("fnc main(): int { return 42; }" + suffix,unit,null);
                compare("fnc main(): int { throw Error(\"failure\"); }" + suffix,unit,Kind.THROW);
                compare("fnc main(): int { raise Error(\"failure\"); }" + suffix,unit,Kind.RAISE);
                cases += 3;
            }
        }
        check(cases == 48);
        for (String bad : List.of("", "../main", "/main", "src//main", "a".repeat(513), "a\tb", "\u00e9")) {
            try {
                compare("fnc main(): int { return 42; }",bad,null);
                throw new AssertionError("malformed unit admitted");
            } catch (IllegalArgumentException expected) {
                check("invalid header".equals(expected.getMessage()));
            }
        }
        System.out.println("PASS 48 single-root wire contracts, 32 distinct backend hints, 7 invalid units; SYNTHETIC_GRAPHS_ONLY");
    }
}

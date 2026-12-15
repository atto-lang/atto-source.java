import dev.oreslang.compiler.ExceptionalSiteSidecarV1;
import dev.oreslang.compiler.ExceptionalSiteSidecarV1.Function;
import dev.oreslang.compiler.ExceptionalSiteSidecarV1.Profile;
import dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Kind;
import dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Node;
import java.util.List;

public final class VerifyExceptionalSidecar {
    static void require(boolean b) { if (!b) throw new AssertionError("sidecar contract"); }
    static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("accepted malformed input");
    }
    public static void main(String[] args) {
        String hash = ExceptionalSiteSidecarV1.digest("fixture\n");
        var ns = List.of(new Node(-1, Kind.ROOT), new Node(0, Kind.TRY), new Node(1, Kind.PROTECTED),
                new Node(2, Kind.THROW), new Node(1, Kind.CATCH), new Node(4, Kind.THROW));
        var f = new Function(0, 0, 0, "probe", ns);
        var g = new Function(0, 1, 0, "probe", ns); // overload/name collision does not alias sites
        String wire = ExceptionalSiteSidecarV1.encode("src/probe.atto", hash, Profile.COMPATIBILITY, List.of(f, g));
        String body = "N\t-1\tROOT\nN\t0\tTRY\nN\t1\tPROTECTED\nN\t2\tTHROW\nN\t1\tCATCH\nN\t4\tTHROW\nE\n";
        require(wire.equals("atto-error-sites-v1\tsrc/probe.atto\t" + hash + "\tCOMPATIBILITY\tPARTIAL\n"
                + "F\t0\t0\t0\t70726f6265\n" + body + "F\t0\t1\t0\t70726f6265\n" + body + "Z\t2\t12\n"));
        require(!hash.equals(ExceptionalSiteSidecarV1.digest("fixture")));
        require(!wire.equals(ExceptionalSiteSidecarV1.encode("src/other.atto", hash, Profile.COMPATIBILITY, List.of(f,g))));
        require(!wire.equals(ExceptionalSiteSidecarV1.encode("src/probe.atto", hash, Profile.STRICT, List.of(f,g))));
        for (String bad : List.of("", "/a", "a/", "a//b", "a/../b", "a/./b", "a\\b", "a\tb", "a\nb", "a:b", "a".repeat(513)))
            reject(() -> ExceptionalSiteSidecarV1.encode(bad, hash, Profile.STRICT, List.of(f)));
        for (String bad : List.of("x", hash.toUpperCase(java.util.Locale.ROOT), "0".repeat(65)))
            reject(() -> ExceptionalSiteSidecarV1.encode("src/p.atto", bad, Profile.STRICT, List.of(f)));
        for (String bad : List.of("", "a\nb", "x\u202e", "x" + (char)0xd800, "a".repeat(257)))
            reject(() -> ExceptionalSiteSidecarV1.encode("p.atto", hash, Profile.STRICT, List.of(new Function(0,0,0,bad,ns))));
        reject(() -> ExceptionalSiteSidecarV1.encode("p.atto", hash, Profile.STRICT, List.of(f,f)));
        reject(() -> ExceptionalSiteSidecarV1.encode("p.atto", hash, Profile.STRICT, List.of(g,f)));
        reject(() -> ExceptionalSiteSidecarV1.encode("p.atto", hash, Profile.STRICT, List.of(new Function(0,0,0,"f",List.of(new Node(-1,Kind.CATCH))))));
        reject(() -> ExceptionalSiteSidecarV1.digest("x" + (char)0xd800));
        reject(() -> ExceptionalSiteSidecarV1.digest("x".repeat(262145)));
        require(ExceptionalSiteSidecarV1.encode("p.atto", hash, Profile.STRICT, List.of()).endsWith("Z\t0\t0\n"));
        for (Kind gap : List.of(Kind.CALL_GAP, Kind.TRAP_GAP, Kind.RECOVER_GAP,
                Kind.AWAIT_GAP, Kind.TASK_GAP, Kind.DEFER_GAP)) {
            var gapNodes = List.of(new Node(-1, Kind.ROOT), new Node(0, gap));
            require(ExceptionalSiteSidecarV1.encode("p.atto", hash, Profile.STRICT,
                    List.of(new Function(0, 0, 0, "f", gapNodes))).contains("N\t0\t" + gap.name() + "\n"));
            require(dev.oreslang.compiler.ExceptionalSiteSkeletonV1.project(gapNodes).origins().isEmpty());
            reject(() -> ExceptionalSiteSidecarV1.encode("p.atto", hash, Profile.STRICT, List.of(
                    new Function(0, 0, 0, "f", List.of(new Node(-1, Kind.ROOT), new Node(0, gap), new Node(1, Kind.THROW))))));
        }
        var wide = new java.util.ArrayList<Node>();
        wide.add(new Node(-1, Kind.ROOT));
        wide.addAll(java.util.Collections.nCopies(2048, new Node(0, Kind.GAP)));
        reject(() -> ExceptionalSiteSidecarV1.encode("p.atto", hash, Profile.STRICT,
                List.of(new Function(0, 0, 0, "f", wide), new Function(0, 1, 0, "g", wide))));
        if (args.length == 1 && args[0].equals("--fixture")) System.out.print(wire);
        else { require(args.length == 0); System.out.println("PASS 48 sidecar controls (partial wire only)"); }
    }
}

import dev.oreslang.compiler.ExceptionalCallSidecarV1;
import dev.oreslang.compiler.ExceptionalCallSidecarV1.Decl;
import dev.oreslang.compiler.ExceptionalCallSidecarV1.Link;
import dev.oreslang.compiler.ExceptionalCallSidecarV1.Boundary;
import dev.oreslang.compiler.ExceptionalSiteSidecarV1;
import dev.oreslang.compiler.ExceptionalSiteSidecarV1.Function;
import dev.oreslang.compiler.ExceptionalSiteSidecarV1.Profile;
import dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Kind;
import dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Node;
import java.util.List;

public final class VerifyExceptionalCallSidecar {
    static void require(boolean b) { if (!b) throw new AssertionError("call sidecar"); }
    static void reject(Runnable r) {
        try { r.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("accepted malformed link");
    }
    static final String HASH = ExceptionalSiteSidecarV1.digest("fixture\n");
    static final Decl A = new Decl(0, 0), B = new Decl(0, 1), C = new Decl(0, 2);
    static final List<Function> FUNCTIONS = List.of(
            new Function(0, 0, 0, "probe", List.of(new Node(-1, Kind.ROOT), new Node(0, Kind.CALL_GAP), new Node(0, Kind.TRAP_GAP))),
            new Function(0, 1, 0, "probe", List.of(new Node(-1, Kind.ROOT), new Node(0, Kind.THROW), new Node(0, Kind.CALL_GAP))),
            new Function(0, 2, 0, "other", List.of(new Node(-1, Kind.ROOT), new Node(0, Kind.PANIC), new Node(0, Kind.AWAIT_GAP))));
    static ExceptionalCallSidecarV1.Bundle encode(List<Link> links) {
        return ExceptionalCallSidecarV1.encode("src/calls.atto", HASH, Profile.COMPATIBILITY, FUNCTIONS, links);
    }
    public static void main(String[] args) {
        Link ab = new Link(A, 1, B, Boundary.DIRECT), ac = new Link(A, 2, C, Boundary.TRAP),
                ba = new Link(B, 2, A, Boundary.DIRECT);
        var bundle = encode(List.of(ab, ac, ba));
        String hash = ExceptionalSiteSidecarV1.digest(bundle.sites());
        require(bundle.calls().equals("atto-error-calls-v1\t" + hash + "\tPARTIAL\nC\t0\t0\t1\t0\t1\tDIRECT\nC\t0\t0\t2\t0\t2\tTRAP\nC\t0\t1\t2\t0\t0\tDIRECT\nZ\t3\n"));
        require(!bundle.calls().equals(encode(List.of(ab, ac)).calls()));
        require(encode(List.of()).calls().endsWith("Z\t0\n"));
        require(encode(List.of(new Link(A, 1, A, Boundary.DIRECT))).calls().contains("C\t0\t0\t1\t0\t0\tDIRECT"));
        reject(() -> encode(List.of(ab, ab)));
        reject(() -> encode(List.of(ac, ab)));
        reject(() -> encode(List.of(new Link(A, 1, B, Boundary.TRAP))));
        reject(() -> encode(List.of(new Link(A, 2, B, Boundary.DIRECT))));
        reject(() -> encode(List.of(new Link(C, 2, A, Boundary.DIRECT))));
        reject(() -> encode(List.of(new Link(B, 1, A, Boundary.DIRECT))));
        reject(() -> encode(List.of(new Link(A, 0, B, Boundary.DIRECT))));
        reject(() -> encode(List.of(new Link(A, -1, B, Boundary.DIRECT))));
        reject(() -> encode(List.of(new Link(A, 3, B, Boundary.DIRECT))));
        reject(() -> encode(List.of(new Link(new Decl(1, 0), 1, B, Boundary.DIRECT))));
        reject(() -> encode(List.of(new Link(A, 1, new Decl(0, 3), Boundary.DIRECT))));
        reject(() -> encode(java.util.Collections.nCopies(4097, ab)));
        var changed = ExceptionalCallSidecarV1.encode("src/calls.atto", HASH, Profile.STRICT, FUNCTIONS, List.of(ab, ac, ba));
        require(!bundle.calls().equals(changed.calls()));
        if (args.length == 1 && args[0].equals("--sites")) System.out.print(bundle.sites());
        else if (args.length == 1 && args[0].equals("--calls")) System.out.print(bundle.calls());
        else { require(args.length == 0); System.out.println("PASS 18 call-sidecar controls"); }
    }
}

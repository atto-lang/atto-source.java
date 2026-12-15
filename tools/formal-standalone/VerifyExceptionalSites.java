import dev.oreslang.compiler.ExceptionalSiteSkeletonV1;
import dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Kind;
import dev.oreslang.compiler.ExceptionalSiteSkeletonV1.Node;
import java.util.ArrayList;
import java.util.List;

public final class VerifyExceptionalSites {
    static void require(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
    static int add(List<Node> ns, int parent, Kind kind) { ns.add(new Node(parent, kind)); return ns.size() - 1; }
    static void rejected(List<Node> ns) {
        try { ExceptionalSiteSkeletonV1.project(ns); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("malformed skeleton accepted");
    }
    public static void main(String[] args) {
        require(args.length == 0, "no args");
        int checks = 0;
        // Construct nested try regions with every path selecting protected,
        // catch, or finally. Oracle is the construction-time scope stack.
        for (int depth = 0; depth <= 5; depth++) {
            int count = 1;
            for (int i = 0; i < depth; i++) count *= 6;
            for (int mask = 0; mask < count; mask++) {
                List<Node> nodes = new ArrayList<>();
                int parent = add(nodes, -1, Kind.ROOT), code = mask;
                List<Integer> expected = new ArrayList<>();
                for (int j = 0; j < depth; j++) {
                    int choice = code % 6; code /= 6;
                    int t = add(nodes, parent, Kind.TRY);
                    int body = add(nodes, t, Kind.PROTECTED);
                    int catcher = choice >= 3 ? -1 : add(nodes, t, Kind.CATCH);
                    int fin = add(nodes, t, Kind.FINALLY);
                    parent = switch (choice % 3) { case 0 -> body; case 1 -> catcher < 0 ? body : catcher; default -> fin; };
                    if (parent == body && catcher >= 0) expected.addFirst(catcher);
                }
                for (Kind channel : List.of(Kind.THROW, Kind.RAISE, Kind.PANIC)) {
                    var input = new ArrayList<>(nodes);
                    int site = add(input, parent, channel);
                    var p = ExceptionalSiteSkeletonV1.project(input);
                    require(!p.proofAvailable() && p.origins().size() == 1, "not proof / one origin");
                    require(p.origins().getFirst().equals(new ExceptionalSiteSkeletonV1.Origin(site, channel,
                            channel == Kind.THROW ? expected : List.of())), "wrong lexical candidate order");
                    checks++;
                }
            }
        }
        Node root = new Node(-1, Kind.ROOT);
        rejected(List.of());
        rejected(List.of(new Node(0, Kind.ROOT)));
        rejected(List.of(root, new Node(1, Kind.BLOCK)));
        rejected(List.of(root, new Node(0, Kind.CATCH)));
        rejected(List.of(root, new Node(0, Kind.TRY), new Node(1, Kind.CATCH)));
        rejected(List.of(root, new Node(0, Kind.TRY), new Node(1, Kind.PROTECTED)));
        rejected(List.of(root, new Node(0, Kind.TRY), new Node(1, Kind.PROTECTED), new Node(1, Kind.CATCH), new Node(1, Kind.CATCH)));
        rejected(List.of(root, new Node(0, Kind.THROW), new Node(1, Kind.GAP)));
        var deep = new ArrayList<Node>(); deep.add(root);
        for (int i = 0; i < 65; i++) deep.add(new Node(i, Kind.BLOCK));
        rejected(deep);
        rejected(java.util.Collections.nCopies(4097, root));
        require(!ExceptionalSiteSkeletonV1.project(List.of(root, new Node(0, Kind.GAP))).proofAvailable(), "empty unknown not proof");
        System.out.println("PASS " + checks + " lexical route projections and 11 controls (structural only)");
    }
}

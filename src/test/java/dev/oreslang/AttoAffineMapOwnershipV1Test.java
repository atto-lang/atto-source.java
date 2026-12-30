package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import dev.oreslang.runtime.OresKeyedMap;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Exact guest/compiler checks for the reconciled affine Map V1 contract. */
final class AttoAffineMapOwnershipV1Test {
    private static int execute(String text) throws Exception {
        OresCompiler.parseAndTypeCheck(text);
        Source source = Source.newBuilder(OresLanguage.ID, text, "affine-map-v1.atto")
                .mimeType(OresLanguage.MIME_TYPE).build();
        try (Context context = Context.newBuilder(OresLanguage.ID)
                .allowAllAccess(false).build()) {
            return context.eval(source).asInt();
        }
    }

    private static void reject(String source) {
        assertThrows(IllegalArgumentException.class,
                () -> OresCompiler.parseAndTypeCheck(source));
    }

    @Test
    void indexedAssignmentAndPutShareRuntimeAndReportPreviousValue() throws Exception {
        assertEquals(42, execute("""
                pub fnc main(): int {
                  let mut m: Map<string,int> = Map.of();
                  m["answer"] = 40;
                  val previous = m.put("answer", 42);
                  if previous.is_none() do return 1; fi
                  if previous.unwrap() != 40 do return 2; fi
                  return m["answer"];
                }
                """));
    }

    @Test
    void failedPutAndIndexedMutationLeaveExistingMapUnchanged() {
        OresKeyedMap<String, Long> map = OresKeyedMap.stringKeys(OresKeyedMap.ValueDomain.INT);
        map.put("answer", 42L);
        assertThrows(NullPointerException.class, () -> map.put("answer", null));
        assertThrows(IllegalArgumentException.class, () -> map.put("\uD800", 9L));
        assertEquals(42L, map.getRequired("answer"));
        assertEquals(1, map.size());
    }

    @Test
    void ownedParameterAndReturnTransferHaveOneOwner() throws Exception {
        assertEquals(42, execute("""
                fnc produce(): Map<string,int> {
                  let mut local: Map<string,int> = Map.of();
                  local.put("answer", 42);
                  return rt take local;
                }
                fnc consume(Map<string,int> input): int {
                  return input["answer"];
                }
                pub fnc main(): int {
                  let Map<string,int> original = produce();
                  return consume(rt take original);
                }
                """));
    }

    @Test
    void sameWriteAuthorityRejectionForBothSpellings() {
        reject("pub fnc main(): void { const m: Map<string,int> = Map.of(); m[\"x\"] = 1; return; }");
        reject("pub fnc main(): void { const m: Map<string,int> = Map.of(); m.put(\"x\",1); return; }");
        reject("pub fnc main(): void { let mut m: Map<string,int> = Map.of(); rt take m; m[\"x\"] = 1; return; }");
        reject("pub fnc main(): void { let mut m: Map<string,int> = Map.of(); rt take m; m.put(\"x\",1); return; }");
    }

    @Test
    void disallowAliasCopyShareAndImplicitOwnedTransfer() {
        reject("pub fnc main(): void { let mut m: Map<string,int> = Map.of(); val alias = m; return; }");
        reject("pub fnc main(): void { let mut m: Map<string,int> = Map.of(); val alias = rt copy m; return; }");
        reject("pub fnc main(): void { let mut m: Map<string,int> = Map.of(); val alias = rt share m; return; }");
        reject("""
                fnc consume(Map<string,int> m): void { return; }
                pub fnc main(): void {
                  let mut m: Map<string,int> = Map.of();
                  consume(m);
                }
                """);
        reject("""
                fnc produce(): Map<string,int> {
                  let mut m: Map<string,int> = Map.of();
                  return m;
                }
                """);
    }

    @Test
    void scopedImmutableBorrowCanReadAnOwnedMap() throws Exception {
        assertEquals(42, execute("""
                fnc read(borrow Map<string,int> view): int {
                  return view["answer"];
                }
                pub fnc main(): int {
                  let mut m: Map<string,int> = Map.of();
                  m.put("answer",42);
                  return read(rt borrow m);
                }
                """));
    }

    @Test
    void exclusiveScopedBorrowMayMutateThroughBothForms() throws Exception {
        assertEquals(42, execute("""
                fnc update(borrow mut Map<string,int> view): void {
                  view["answer"] = 40;
                  view.put("answer", 42);
                  return;
                }
                pub fnc main(): int {
                  let mut m: Map<string,int> = Map.of();
                  update(rt mut borrow m);
                  return m["answer"];
                }
                """));
    }

    @Test
    void immutableBorrowCannotBeUpgradedIntoMapWriteAuthority() {
        reject("""
                fnc bad(borrow Map<string,int> view): void {
                  view.put("answer",42);
                  return;
                }
                """);
        reject("""
                fnc bad(borrow Map<string,int> view): void {
                  view["answer"] = 42;
                  return;
                }
                """);
    }

    @Test
    void denyActorBoundaryAndBorrowAliasEscapes() {
        reject("actor fnc forbidden(Map<string,int> m): void { return; }");
        reject("""
                pub fnc main(): void {
                  let mut m: Map<string,int> = Map.of();
                  val loan = borrow! m;
                  val moved = take! m;
                  stdio.println(loan.size);
                  return;
                }
                """);
    }
}
